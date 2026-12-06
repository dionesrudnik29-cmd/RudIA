package com.rud.ia

import com.android.apksig.ApkSigner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipException
import java.util.zip.ZipOutputStream
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

/** Um item do APK. Somente textos pequenos e legíveis podem ser enviados à IA. */
data class ApkEntry(val path: String, val size: Long, val editable: Boolean)

/**
 * Lê e grava APKs sem carregar o pacote inteiro na memória. A IA altera arquivos
 * de texto internos; a cópia final recebe uma assinatura nova e o original não muda.
 */
object ProjectEditor {
    const val MAX_APK_BYTES = 1024L * 1024 * 1024
    const val MAX_EDIT_CHARS = 4000
    private const val MAX_TEXT_BYTES = MAX_EDIT_CHARS * 2
    private const val EDITOR_KEY_PASSWORD = "rudia-editor-local"

    private val TEXT_EXT = setOf(
        "xml", "json", "properties", "txt", "md", "html", "htm", "css", "js",
        "ts", "tsx", "jsx", "c", "cpp", "h", "yml", "yaml", "toml", "cfg",
        "ini", "lua", "smali", "csv"
    )

    fun checkApkSize(size: Long) {
        if (size > MAX_APK_BYTES) throw ModelException("O APK passa de 1 GB. Escolha um arquivo de até 1 GB.")
        if (size == 0L) throw ModelException("Esse APK está vazio.")
    }

    fun isEditable(path: String, size: Long): Boolean {
        if (path.endsWith("/") || size <= 0 || size > MAX_TEXT_BYTES) return false
        val name = path.substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in TEXT_EXT
    }

    /** Copia no máximo 1 GB para o armazenamento privado, em blocos pequenos. */
    fun copyApk(input: InputStream, destination: File) {
        var total = 0L
        try {
            input.use { source ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > MAX_APK_BYTES) {
                            throw ModelException("O APK passa de 1 GB. Escolha um arquivo de até 1 GB.")
                        }
                        output.write(buffer, 0, n)
                    }
                }
            }
            checkApkSize(total)
        } catch (t: Throwable) {
            destination.delete()
            throw t
        }
    }

    /** Examina o APK e testa os candidatos para não mostrar XML binário como texto. */
    fun inspectApk(file: File): List<ApkEntry> {
        try {
            ZipFile(file).use { zip ->
                val result = ArrayList<ApkEntry>()
                var hasManifest = false
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val path = safePath(entry) ?: continue
                    if (entry.isDirectory) continue
                    if (path == "AndroidManifest.xml") hasManifest = true
                    val size = entry.size
                    val editable = isEditable(path, size) && readText(zip, entry) != null
                    result += ApkEntry(path, size, editable)
                }
                if (!hasManifest) throw ModelException("Esse arquivo não tem a estrutura de um APK Android.")
                return result
            }
        } catch (e: ModelException) {
            throw e
        } catch (e: ZipException) {
            throw ModelException("Não foi possível ler esse APK. Ele pode estar incompleto ou protegido.")
        } catch (e: Exception) {
            throw ModelException("Não foi possível abrir esse APK: ${e.message ?: "arquivo inválido"}")
        }
    }

    fun readText(file: File, path: String): String {
        try {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry(path) ?: throw ModelException("O arquivo interno não foi encontrado.")
                return readText(zip, entry)
                    ?: throw ModelException("Esse arquivo está em formato binário e não pode ser editado como texto.")
            }
        } catch (e: ModelException) {
            throw e
        } catch (e: Exception) {
            throw ModelException("Falha ao ler $path.")
        }
    }

    private fun readText(zip: ZipFile, entry: ZipEntry): String? {
        if (!isEditable(entry.name, entry.size)) return null
        val bytes = zip.getInputStream(entry).use { it.readBytesLimited(MAX_TEXT_BYTES) }
        if (bytes.any { it == 0.toByte() }) return null
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString().takeIf { it.length <= MAX_EDIT_CHARS }
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun InputStream.readBytesLimited(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (total <= limit) {
            val n = read(buffer, 0, minOf(buffer.size, limit + 1 - total))
            if (n < 0) break
            total += n
            out.write(buffer, 0, n)
        }
        if (total > limit) throw ModelException("Esse arquivo interno é grande demais para a IA.")
        return out.toByteArray()
    }

    /**
     * Regrava o APK em streaming. Entradas armazenadas continuam sem compressão;
     * bibliotecas nativas e resources.arsc recebem o alinhamento exigido pelo Android.
     */
    fun writeApk(source: File, replacements: Map<String, String>, destination: File) {
        try {
            ZipFile(source).use { zip ->
                CountingOutputStream(FileOutputStream(destination)).use { counted ->
                    ZipOutputStream(counted).use { output ->
                        val entries = zip.entries()
                        while (entries.hasMoreElements()) {
                            val original = entries.nextElement()
                            val path = safePath(original) ?: continue
                            if (original.isDirectory || isOldSignature(path)) continue
                            val replacement = replacements[path]
                            val outEntry = ZipEntry(path)
                            if (original.time >= 0) outEntry.time = original.time
                            if (replacement != null) {
                                outEntry.method = ZipEntry.DEFLATED
                                output.putNextEntry(outEntry)
                                output.write(replacement.toByteArray(Charsets.UTF_8))
                            } else {
                                outEntry.method = original.method
                                if (original.method == ZipEntry.STORED) {
                                    outEntry.size = original.size
                                    outEntry.compressedSize = original.size
                                    outEntry.crc = original.crc
                                    alignmentExtra(path, counted.count)?.let { outEntry.extra = it }
                                }
                                output.putNextEntry(outEntry)
                                zip.getInputStream(original).use { input -> input.copyTo(output, 128 * 1024) }
                            }
                            output.closeEntry()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            destination.delete()
            throw t
        }
    }

    /** Assina a cópia com uma chave privada criada e guardada apenas neste app. */
    fun signApk(unsigned: File, signed: File, keyStoreFile: File) {
        signed.delete()
        val (key, certificate) = loadOrCreateEditorKey(keyStoreFile)
        val config = ApkSigner.SignerConfig.Builder("RudIAEditor", key, listOf(certificate)).build()
        try {
            ApkSigner.Builder(listOf(config))
                .setInputApk(unsigned)
                .setOutputApk(signed)
                .setMinSdkVersion(24)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .build()
                .sign()
        } catch (t: Throwable) {
            signed.delete()
            throw t
        }
    }

    @Synchronized
    private fun loadOrCreateEditorKey(file: File): Pair<java.security.PrivateKey, X509Certificate> {
        val password = EDITOR_KEY_PASSWORD.toCharArray()
        val store = KeyStore.getInstance("PKCS12")
        if (file.exists() && file.length() > 0) {
            FileInputStream(file).use { store.load(it, password) }
            val alias = store.aliases().nextElement()
            val key = store.getKey(alias, password) as java.security.PrivateKey
            return key to store.getCertificate(alias) as X509Certificate
        }
        store.load(null, password)
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048, SecureRandom())
        val pair = generator.generateKeyPair()
        val now = System.currentTimeMillis()
        val name = X500Name("CN=Rud IA APK Editor")
        val holder = JcaX509v3CertificateBuilder(
            name,
            BigInteger(64, SecureRandom()),
            Date(now - 24L * 60 * 60 * 1000),
            Date(now + 3650L * 24 * 60 * 60 * 1000),
            name,
            pair.public
        ).build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private))
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(holder.encoded)) as X509Certificate
        store.setKeyEntry("editor", pair.private, password, arrayOf(certificate))
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { store.store(it, password) }
        return pair.private to certificate
    }

    private fun safePath(entry: ZipEntry): String? {
        val path = entry.name.replace('\\', '/')
        return path.takeUnless {
            it.isBlank() || it.startsWith("/") || it.split('/').any { part -> part == ".." }
        }
    }

    private fun isOldSignature(path: String): Boolean {
        val upper = path.uppercase()
        if (!upper.startsWith("META-INF/")) return false
        val name = upper.substringAfterLast('/')
        return name == "MANIFEST.MF" || name.endsWith(".SF") || name.endsWith(".RSA") ||
            name.endsWith(".DSA") || name.endsWith(".EC")
    }

    private fun alignmentExtra(path: String, offset: Long): ByteArray? {
        val alignment = when {
            path.endsWith(".so") && path.startsWith("lib/") -> 4096
            path == "resources.arsc" -> 4
            else -> return null
        }
        val nameLength = path.toByteArray(Charsets.UTF_8).size
        var extraLength = (alignment - ((offset + 30 + nameLength) % alignment)).toInt() % alignment
        if (extraLength in 1..3) extraLength += alignment
        if (extraLength == 0) return null
        val extra = ByteArray(extraLength)
        extra[0] = 0x35
        extra[1] = 0xD9.toByte()
        val payload = extraLength - 4
        extra[2] = (payload and 0xFF).toByte()
        extra[3] = ((payload ushr 8) and 0xFF).toByte()
        return extra
    }

    fun buildPrompt(path: String, content: String, request: String): String =
        "<|im_start|>system\nVocê é um programador experiente. Modifique o arquivo de texto do APK do usuário " +
            "conforme o pedido. Responda SOMENTE com o arquivo completo modificado, dentro de um único bloco ```, " +
            "sem explicações e sem omitir partes. Não invente alterações em arquivos que não foram fornecidos.<|im_end|>\n" +
            "<|im_start|>user\nArquivo: $path\n```\n$content\n```\n\nPedido: ${request.trim()}<|im_end|>\n" +
            "<|im_start|>assistant\n<think>\n\n</think>\n\n"

    private val SYNONYMS = mapOf(
        "moeda" to listOf("coin", "coins", "gold", "money", "cash", "gem", "gems", "diamond", "currency"),
        "dinheiro" to listOf("money", "cash", "coin", "gold", "currency"),
        "ouro" to listOf("gold", "coin"),
        "diamante" to listOf("diamond", "gem", "gems"),
        "vida" to listOf("life", "lives", "health", "hp"),
        "energia" to listOf("energy", "stamina"),
        "nome" to listOf("name", "app_name", "label", "title"),
        "titulo" to listOf("title", "name", "label"),
        "cor" to listOf("color", "colour", "theme"),
        "nivel" to listOf("level", "lvl"),
        "fase" to listOf("level", "stage"),
        "pontos" to listOf("score", "points"),
        "anuncio" to listOf("ad", "ads", "admob", "banner"),
        "velocidade" to listOf("speed", "velocity"),
        "dano" to listOf("damage", "attack", "dmg"),
        "preco" to listOf("price", "cost"),
        "texto" to listOf("text", "string", "label")
    )

    private fun normalize(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")

    /** Palavras de busca do pedido, incluindo equivalentes em inglês. */
    fun searchTerms(request: String): Set<String> {
        val words = normalize(request).split(Regex("[^a-z0-9_]+")).filter { it.length >= 3 }
        val terms = LinkedHashSet<String>()
        for (w in words) {
            terms += w
            val root = w.removeSuffix("s")
            SYNONYMS[root]?.let { terms += it }
            SYNONYMS[w]?.let { terms += it }
        }
        return terms
    }

    /** Escolhe o arquivo de texto do APK que mais tem relação com o pedido. */
    fun findBestFile(texts: Map<String, String>, request: String): String? {
        val terms = searchTerms(request)
        if (terms.isEmpty()) return null
        var best: String? = null
        var bestScore = 0
        for ((path, text) in texts) {
            val body = normalize(text)
            val name = normalize(path)
            var score = 0
            for (t in terms) {
                score += Regex(Regex.escape(t)).findAll(body).count().coerceAtMost(20)
                if (name.contains(t)) score += 5
            }
            if (score > bestScore) { bestScore = score; best = path }
        }
        return best
    }

    fun extractCode(raw: String): String {
        val text = PromptBuilder.clean(raw)
        val start = text.indexOf("```")
        if (start < 0) return text.trim()
        val bodyStart = text.indexOf('\n', start).let { if (it < 0) start + 3 else it + 1 }
        val end = text.indexOf("```", bodyStart)
        val body = if (end < 0) text.substring(bodyStart) else text.substring(bodyStart, end)
        return body.trimEnd('\n', ' ') + "\n"
    }

    private class CountingOutputStream(output: OutputStream) : FilterOutputStream(output) {
        var count: Long = 0
            private set

        override fun write(value: Int) {
            out.write(value)
            count++
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            out.write(buffer, offset, length)
            count += length
        }
    }
}

package com.rud.ia

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Um arquivo dentro do projeto (ZIP) aberto no editor. */
class ProjectFile(val path: String, val bytes: ByteArray)

/**
 * Funções puras do editor de projetos: ler/gravar ZIP, escolher arquivos de
 * texto editáveis, montar o pedido para a IA e extrair o código da resposta.
 */
object ProjectEditor {

    const val MAX_ZIP_BYTES = 60L * 1024 * 1024
    const val MAX_EDIT_CHARS = 4000

    private val TEXT_EXT = setOf(
        "kt", "kts", "java", "xml", "json", "gradle", "properties", "txt", "md",
        "html", "htm", "css", "js", "ts", "tsx", "jsx", "py", "c", "cpp", "h",
        "yml", "yaml", "toml", "cfg", "ini", "lua", "smali", "csv"
    )

    fun isEditable(path: String, size: Int): Boolean {
        if (path.endsWith("/") || size <= 0 || size > MAX_EDIT_CHARS * 2) return false
        val name = path.substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in TEXT_EXT
    }

    /** Lê o ZIP inteiro na memória. Ignora caminhos perigosos ("../"). */
    fun readZip(input: InputStream): List<ProjectFile> {
        val files = ArrayList<ProjectFile>()
        var total = 0L
        ZipInputStream(input).use { zip ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.replace('\\', '/')
                if (entry.isDirectory || name.startsWith("/") || name.split('/').any { it == ".." }) continue
                val out = ByteArrayOutputStream()
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > MAX_ZIP_BYTES) throw ModelException("O projeto é grande demais (limite de 60 MB).")
                    out.write(buffer, 0, n)
                }
                files += ProjectFile(name, out.toByteArray())
            }
        }
        if (files.isEmpty()) throw ModelException("Esse arquivo não é um ZIP de projeto válido.")
        return files
    }

    fun writeZip(files: List<ProjectFile>, output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            for (f in files) {
                zip.putNextEntry(ZipEntry(f.path))
                zip.write(f.bytes)
                zip.closeEntry()
            }
        }
    }

    fun replace(files: List<ProjectFile>, path: String, text: String): List<ProjectFile> =
        files.map { if (it.path == path) ProjectFile(path, text.toByteArray(Charsets.UTF_8)) else it }

    fun buildPrompt(path: String, content: String, request: String): String =
        "<|im_start|>system\nVocê é um programador experiente. Modifique o arquivo do projeto do usuário " +
            "conforme o pedido. Responda SOMENTE com o arquivo completo modificado, dentro de um único bloco ```, " +
            "sem explicações e sem omitir partes.<|im_end|>\n" +
            "<|im_start|>user\nArquivo: $path\n```\n$content\n```\n\nPedido: ${request.trim()}<|im_end|>\n" +
            "<|im_start|>assistant\n<think>\n\n</think>\n\n"

    /** Pega o conteúdo do primeiro bloco ``` da resposta (ou o texto todo). */
    fun extractCode(raw: String): String {
        val text = PromptBuilder.clean(raw)
        val start = text.indexOf("```")
        if (start < 0) return text.trim()
        val bodyStart = text.indexOf('\n', start).let { if (it < 0) start + 3 else it + 1 }
        val end = text.indexOf("```", bodyStart)
        val body = if (end < 0) text.substring(bodyStart) else text.substring(bodyStart, end)
        return body.trimEnd('\n', ' ') + "\n"
    }
}

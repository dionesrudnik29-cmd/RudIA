package com.rud.ia

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class EditorState(
    val projectName: String? = null,
    val entries: List<ApkEntry> = emptyList(),
    val selected: String? = null,
    val selectedText: String? = null,
    val busy: String? = null,
    val generating: Boolean = false,
    val proposal: String? = null,
    val changed: Map<String, String> = emptyMap(),
    val error: String? = null,
    val info: String? = null
) {
    val editable get() = entries.filter { it.editable }
}

class EditorViewModel(app: Application) : AndroidViewModel(app) {
    private val engine = LocalModelEngine.get(app)
    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state.asStateFlow()
    private var job: Job? = null
    private var sourceApk: File? = null

    fun open(uri: Uri, name: String) {
        if (_state.value.generating || _state.value.busy != null) return
        _state.update { it.copy(busy = "Abrindo o APK…", error = null, info = null) }
        viewModelScope.launch {
            val resolver = getApplication<Application>().contentResolver
            val destination = File(getApplication<Application>().cacheDir, "editor-${System.nanoTime()}.apk")
            try {
                withContext(Dispatchers.IO) {
                    val declaredSize = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
                    } ?: -1L
                    if (declaredSize > ProjectEditor.MAX_APK_BYTES) ProjectEditor.checkApkSize(declaredSize)
                    val input = resolver.openInputStream(uri) ?: throw ModelException("Não foi possível abrir o arquivo.")
                    ProjectEditor.copyApk(input, destination)
                    val entries = ProjectEditor.inspectApk(destination)
                    val old = sourceApk
                    sourceApk = destination
                    old?.delete()
                    _state.value = EditorState(
                        projectName = name,
                        entries = entries,
                        info = if (entries.none { it.editable })
                            "Esse APK não tem textos compatíveis para editar. O código e os recursos dele estão compilados." else null
                    )
                }
            } catch (e: CancellationException) {
                destination.delete()
                throw e
            } catch (e: Throwable) {
                destination.delete()
                _state.update { it.copy(busy = null, error = e.message ?: "Falha ao abrir o APK.") }
            }
        }
    }

    fun select(path: String?) {
        if (_state.value.generating || (_state.value.busy != null && path != null)) return
        if (path == null) {
            _state.update { it.copy(selected = null, selectedText = null, proposal = null, error = null, busy = null) }
            return
        }
        val source = sourceApk ?: return
        _state.update { it.copy(selected = path, selectedText = null, proposal = null, error = null, busy = "Lendo o arquivo…") }
        viewModelScope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    _state.value.changed[path] ?: ProjectEditor.readText(source, path)
                }
                _state.update {
                    if (it.selected == path) it.copy(selectedText = text, busy = null) else it
                }
            } catch (e: Throwable) {
                _state.update { if (it.selected == path) it.copy(busy = null, error = e.message ?: "Falha ao ler o arquivo.") else it }
            }
        }
    }

    /** O usuário só diz o que quer; a IA procura o arquivo certo e já faz a alteração. */
    fun askAnywhere(request: String) {
        val s = _state.value
        if (request.isBlank() || s.generating || s.busy != null) return
        val source = sourceApk ?: return
        _state.update { it.copy(busy = "Procurando onde fica isso no APK…", error = null, info = null) }
        viewModelScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    val texts = HashMap<String, String>()
                    for (e in _state.value.editable.take(3000)) {
                        val t = _state.value.changed[e.path] ?: runCatching { ProjectEditor.readText(source, e.path) }.getOrNull()
                        if (t != null) texts[e.path] = t
                    }
                    ProjectEditor.findBestFile(texts, request)?.let { it to texts.getValue(it) }
                }
                if (found == null) {
                    _state.update { it.copy(busy = null, error = "Não achei nada sobre isso nos arquivos de texto do APK. Tente outras palavras (ex.: \"coins\", \"gold\") ou escolha um arquivo da lista.") }
                    return@launch
                }
                _state.update { it.copy(busy = null, selected = found.first, selectedText = found.second, proposal = null, info = "Encontrei em ${found.first} 🔎") }
                ask(request)
            } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                _state.update { it.copy(busy = null, error = e.message ?: "Falha ao procurar no APK.") }
            }
        }
    }

    fun ask(request: String) {
        val s = _state.value
        val path = s.selected ?: return
        val content = s.selectedText ?: return
        if (request.isBlank() || s.generating) return
        if (!engine.isLoaded) {
            _state.update { it.copy(error = "A IA ainda não está pronta. Aguarde ela carregar na tela de conversa.") }
            return
        }
        _state.update { it.copy(generating = true, proposal = "", error = null) }
        job = viewModelScope.launch {
            try {
                val result = withContext(ModelDispatcher) {
                    val prompt = ProjectEditor.buildPrompt(path, content, request)
                    val used = engine.countTokens(prompt)
                    val maxNew = engine.contextSize - used - 16
                    if (maxNew < engine.countTokens(content) + 32) {
                        throw ModelException("Esse arquivo é grande demais para a IA do celular reescrever. Escolha um arquivo menor.")
                    }
                    val raw = engine.generate(prompt, maxNew) { partial ->
                        _state.update { it.copy(proposal = ProjectEditor.extractCode(partial)) }
                    }
                    ProjectEditor.extractCode(raw)
                }
                _state.update {
                    if (result.isBlank()) it.copy(proposal = null, error = "A IA não devolveu o arquivo. Tente explicar o pedido de outro jeito.")
                    else it.copy(proposal = result)
                }
            } catch (e: CancellationException) {
                engine.stop()
                throw e
            } catch (e: Throwable) {
                _state.update { it.copy(proposal = null, error = e.message ?: "Falha ao gerar a alteração.") }
            } finally {
                _state.update { it.copy(generating = false) }
            }
        }
    }

    fun stop() = engine.stop()

    fun apply() {
        val s = _state.value
        val path = s.selected ?: return
        val text = s.proposal ?: return
        if (s.generating) return
        _state.update {
            it.copy(
                selectedText = text,
                proposal = null,
                changed = it.changed + (path to text),
                info = "Alteração aplicada. Toque em Salvar APK para guardar a cópia."
            )
        }
    }

    fun discard() = _state.update { it.copy(proposal = null) }

    fun save(uri: Uri) {
        if (_state.value.generating || _state.value.busy != null) return
        val source = sourceApk ?: return
        val replacements = _state.value.changed
        val cache = getApplication<Application>().cacheDir
        val unsigned = File(cache, "editor-unsigned.apk")
        val signed = File(cache, "editor-signed.apk")
        val keyStore = File(getApplication<Application>().filesDir, "editor-signing.p12")
        viewModelScope.launch {
            _state.update { it.copy(busy = "Salvando e assinando o APK…", error = null) }
            try {
                withContext(Dispatchers.IO) {
                    ProjectEditor.writeApk(source, replacements, unsigned)
                    ProjectEditor.signApk(unsigned, signed, keyStore)
                    getApplication<Application>().contentResolver.openOutputStream(uri, "w")?.use { output ->
                        signed.inputStream().use { input -> input.copyTo(output, 128 * 1024) }
                    } ?: throw ModelException("Não foi possível salvar.")
                }
                _state.update { it.copy(busy = null, info = "APK editado e assinado! O original não foi alterado. ✅") }
            } catch (e: CancellationException) {
                _state.update { it.copy(busy = null) }
                throw e
            } catch (e: Throwable) {
                _state.update { it.copy(busy = null, error = e.message ?: "Falha ao salvar o APK.") }
            } finally {
                unsigned.delete()
                signed.delete()
            }
        }
    }

    fun consumeInfo() = _state.update { it.copy(info = null) }

    override fun onCleared() {
        if (_state.value.generating) engine.stop()
        sourceApk?.delete()
        super.onCleared()
    }
}

private val EBg = Color(0xFF0B0714)
private val EPanel = Color(0xFF191027)
private val EHigh = Color(0xFF241838)
private val EViolet = Color(0xFF9B5CFF)
private val ENeon = Color(0xFFC5A0FF)
private val EText = Color(0xFFF7F1FF)
private val EMuted = Color(0xFFB9AACD)
private val ERed = Color(0xFFFF6B81)
private val EGreen = Color(0xFF5BE49B)

@Composable
fun ProjectEditorDialog(chatBusy: Boolean, onClose: () -> Unit, vm: EditorViewModel = viewModel()) {
    val s by vm.state.collectAsState()
    var request by remember { mutableStateOf("") }
    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.open(uri, uri.lastPathSegment?.substringAfterLast('/') ?: "app.apk")
    }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")) { uri ->
        if (uri != null) vm.save(uri)
    }
    BackHandler { if (s.selected != null) vm.select(null) else onClose() }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Column(Modifier.fillMaxSize().background(EBg).safeDrawingPadding().imePadding().padding(16.dp)) {
            Row {
                Column(Modifier.weight(1f)) {
                    Text("🛠️ Editor de APK", color = EText, fontSize = 20.sp, fontWeight = FontWeight.Black)
                    Text(s.projectName ?: "Abra um APK direto do celular • até 1 GB", color = EMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Pill(if (s.selected != null) "Voltar" else "Fechar", filled = false) { if (s.selected != null) vm.select(null) else onClose() }
            }
            Spacer(Modifier.height(10.dp))
            s.error?.let { Text(it, color = ERed, fontSize = 13.sp); Spacer(Modifier.height(6.dp)) }
            s.info?.let { Text(it, color = EGreen, fontSize = 13.sp, modifier = Modifier.clickable { vm.consumeInfo() }); Spacer(Modifier.height(6.dp)) }
            s.busy?.let { Text(it, color = EText); LinearProgressIndicator(Modifier.fillMaxWidth(), color = ENeon) }

            val selectedText = s.selectedText
            if (s.selected == null || selectedText == null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill("Abrir APK", filled = true, modifier = Modifier.weight(1f)) {
                        openLauncher.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream", "*/*"))
                    }
                    if (s.entries.isNotEmpty()) Pill("Salvar APK", filled = false) {
                        saveLauncher.launch((s.projectName ?: "app").removeSuffix(".apk") + "-editado.apk")
                    }
                }
                Spacer(Modifier.height(10.dp))
                if (s.entries.isEmpty()) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        Text(
                            "Como funciona:\n1. Baixe um APK que você tem permissão para modificar.\n2. Toque em Abrir APK. O limite é 1 GB.\n3. Escolha um arquivo de texto interno e diga o que mudar.\n4. Confira a sugestão, toque em Aplicar e salve o novo APK assinado.\n\n" +
                                "Importante: a maioria dos APKs prontos tem código e telas compilados. Nesses casos, talvez não apareça nada editável; para mudar qualquer parte, ainda é necessário o código-fonte. Moedas guardadas no servidor de um jogo não mudam no APK.\n\n" +
                                "O APK editado usa uma assinatura nova. Para instalar sobre um app com outra assinatura, o Android pode exigir desinstalar o original; faça backup antes.",
                            color = EMuted,
                            fontSize = 13.sp
                        )
                    }
                } else {
                    Text("ARQUIVOS DE TEXTO EDITÁVEIS (${s.editable.size})", color = EMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    if (s.editable.isEmpty()) {
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                            Text("Nenhum arquivo compatível foi encontrado. Este APK está compilado e a IA não consegue transformar o código dele em texto editável no celular.", color = EMuted, fontSize = 13.sp)
                        }
                    } else {
                        Text("O que você quer mudar? A IA procura o arquivo sozinha.", color = EText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(6.dp))
                        TextField(
                            value = request,
                            onValueChange = { request = it },
                            modifier = Modifier.fillMaxWidth().heightIn(max = 120.dp),
                            placeholder = { Text("Ex.: comece com 99999 moedas", color = EMuted) },
                            colors = TextFieldDefaults.colors(focusedContainerColor = EHigh, unfocusedContainerColor = EHigh, focusedTextColor = EText, unfocusedTextColor = EText, cursorColor = ENeon)
                        )
                        Spacer(Modifier.height(6.dp))
                        if (chatBusy) Text("Aguarde a resposta da conversa terminar.", color = EMuted, fontSize = 12.sp)
                        else Pill("Pedir à IA ✨", filled = true, modifier = Modifier.fillMaxWidth()) { vm.askAnywhere(request) }
                        Spacer(Modifier.height(10.dp))
                        Text("Ou escolha um arquivo:", color = EMuted, fontSize = 12.sp)
                        Spacer(Modifier.height(4.dp))
                        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            items(s.editable, key = { it.path }) { f ->
                                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(EPanel).clickable { vm.select(f.path) }.padding(12.dp)) {
                                    Text(f.path, color = EText, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    if (f.path in s.changed) Text("editado", color = EGreen, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            } else {
                Text(s.selected ?: "", color = ENeon, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                val shown = s.proposal ?: selectedText
                Text(if (s.proposal != null) "Sugestão da IA" else "Arquivo atual", color = EMuted, fontSize = 11.sp)
                Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(EPanel)
                    .border(1.dp, if (s.proposal != null) EViolet else Color.Transparent, RoundedCornerShape(12.dp))
                    .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(10.dp)) {
                    Text(shown, color = EText, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
                Spacer(Modifier.height(8.dp))
                when {
                    s.generating -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth(), color = ENeon)
                        Spacer(Modifier.height(6.dp))
                        Pill("Parar", filled = false, modifier = Modifier.fillMaxWidth()) { vm.stop() }
                    }
                    s.proposal != null -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill("Aplicar ✅", filled = true, modifier = Modifier.weight(1f)) { vm.apply() }
                        Pill("Descartar", filled = false, modifier = Modifier.weight(1f)) { vm.discard() }
                    }
                    else -> {
                        TextField(
                            value = request,
                            onValueChange = { request = it },
                            modifier = Modifier.fillMaxWidth().heightIn(max = 140.dp),
                            placeholder = { Text("Ex.: comece o jogador com 99999 moedas", color = EMuted) },
                            colors = TextFieldDefaults.colors(focusedContainerColor = EHigh, unfocusedContainerColor = EHigh, focusedTextColor = EText, unfocusedTextColor = EText, cursorColor = ENeon)
                        )
                        Spacer(Modifier.height(6.dp))
                        if (chatBusy) Text("Aguarde a resposta da conversa terminar.", color = EMuted, fontSize = 12.sp)
                        else Pill("Pedir à IA ✨", filled = true, modifier = Modifier.fillMaxWidth()) { vm.ask(request) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Pill(text: String, filled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.height(44.dp).clip(RoundedCornerShape(22.dp))
            .then(if (filled) Modifier.background(EViolet) else Modifier.border(1.dp, ENeon, RoundedCornerShape(22.dp)))
            .clickable(onClick = onClick).padding(horizontal = 16.dp),
        contentAlignment = androidx.compose.ui.Alignment.Center
    ) { Text(text, color = if (filled) Color.White else ENeon, fontWeight = FontWeight.SemiBold, fontSize = 14.sp) }
}

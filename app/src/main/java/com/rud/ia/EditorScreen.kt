package com.rud.ia

import android.app.Application
import android.net.Uri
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
import androidx.compose.foundation.layout.width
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
    val files: List<ProjectFile> = emptyList(),
    val selected: String? = null,
    val busy: String? = null,
    val generating: Boolean = false,
    val proposal: String? = null,
    val changed: Set<String> = emptySet(),
    val error: String? = null,
    val info: String? = null
) {
    val editable get() = files.filter { ProjectEditor.isEditable(it.path, it.bytes.size) }
    val selectedText get() = files.firstOrNull { it.path == selected }?.let { String(it.bytes, Charsets.UTF_8) }
}

class EditorViewModel(app: Application) : AndroidViewModel(app) {
    private val engine = LocalModelEngine.get(app)
    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state.asStateFlow()
    private var job: Job? = null

    fun open(uri: Uri, name: String) {
        if (_state.value.generating) return
        _state.update { it.copy(busy = "Abrindo o projeto…", error = null) }
        viewModelScope.launch {
            try {
                val files = withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { ProjectEditor.readZip(it) }
                        ?: throw ModelException("Não foi possível abrir o arquivo.")
                }
                _state.value = EditorState(projectName = name, files = files,
                    info = if (files.none { ProjectEditor.isEditable(it.path, it.bytes.size) })
                        "Nenhum arquivo de código pequeno o bastante para editar foi encontrado." else null)
            } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                _state.update { it.copy(busy = null, error = e.message ?: "Falha ao abrir o projeto.") }
            }
        }
    }

    fun select(path: String?) {
        if (_state.value.generating) return
        _state.update { it.copy(selected = path, proposal = null, error = null) }
    }

    fun ask(request: String) {
        val s = _state.value
        val path = s.selected ?: return
        val content = s.selectedText ?: return
        if (request.isBlank() || s.generating) return
        if (!engine.isLoaded) { _state.update { it.copy(error = "A IA ainda não está pronta. Aguarde ela carregar na tela de conversa.") }; return }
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
                    val raw = engine.generate(prompt, maxNew) { partial -> _state.update { it.copy(proposal = ProjectEditor.extractCode(partial)) } }
                    ProjectEditor.extractCode(raw)
                }
                _state.update {
                    if (result.isBlank()) it.copy(proposal = null, error = "A IA não devolveu o arquivo. Tente explicar o pedido de outro jeito.")
                    else it.copy(proposal = result)
                }
            } catch (e: CancellationException) { engine.stop(); throw e } catch (e: Throwable) {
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
        _state.update { it.copy(files = ProjectEditor.replace(it.files, path, text), proposal = null, changed = it.changed + path, info = "Alteração aplicada. Salve o projeto para guardar.") }
    }

    fun discard() = _state.update { it.copy(proposal = null) }

    fun save(uri: Uri) {
        val files = _state.value.files
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri, "w")?.use { ProjectEditor.writeZip(files, it) }
                        ?: throw ModelException("Não foi possível salvar.")
                }
                _state.update { it.copy(info = "Projeto salvo! O ZIP original não foi alterado. ✅") }
            } catch (e: Throwable) {
                _state.update { it.copy(error = e.message ?: "Falha ao salvar.") }
            }
        }
    }

    fun consumeInfo() = _state.update { it.copy(info = null) }

    override fun onCleared() { if (_state.value.generating) engine.stop(); super.onCleared() }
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
        if (uri != null) vm.open(uri, uri.lastPathSegment?.substringAfterLast('/') ?: "projeto.zip")
    }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) vm.save(uri)
    }
    BackHandler { if (s.selected != null) vm.select(null) else onClose() }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Column(Modifier.fillMaxSize().background(EBg).safeDrawingPadding().imePadding().padding(16.dp)) {
            Row {
                Column(Modifier.weight(1f)) {
                    Text("🛠️ Editor de apps", color = EText, fontSize = 20.sp, fontWeight = FontWeight.Black)
                    Text(s.projectName ?: "Abra o ZIP do código de um app seu", color = EMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                    Pill("Abrir projeto (.zip)", filled = true, modifier = Modifier.weight(1f)) { openLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*")) }
                    if (s.files.isNotEmpty()) Pill("Salvar ZIP", filled = false) { saveLauncher.launch((s.projectName ?: "projeto").removeSuffix(".zip") + "-editado.zip") }
                }
                Spacer(Modifier.height(10.dp))
                if (s.files.isEmpty()) {
                    Text("Como funciona:\n1. Abra o código-fonte do seu app em ZIP (ex.: baixado do GitHub).\n2. Escolha um arquivo e diga o que mudar.\n3. Confira a sugestão e toque em Aplicar.\n4. Salve o ZIP e gere o APK (por exemplo, enviando ao GitHub).\n\nO arquivo original nunca é alterado. A IA do celular consegue reescrever arquivos de até cerca de 4 mil caracteres.", color = EMuted, fontSize = 13.sp)
                } else {
                    Text("ARQUIVOS EDITÁVEIS (${s.editable.size})", color = EMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(s.editable, key = { it.path }) { f ->
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(EPanel).clickable { vm.select(f.path) }.padding(12.dp)) {
                                Text(f.path, color = EText, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (f.path in s.changed) Text("editado", color = EGreen, fontSize = 11.sp)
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
                            value = request, onValueChange = { request = it }, modifier = Modifier.fillMaxWidth().heightIn(max = 140.dp),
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

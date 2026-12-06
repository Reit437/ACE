package com.ace.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.util.Log
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import com.chaquo.python.Python
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.UserProfileChangeRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.TimeUnit

data class ChatMessage(val role: String, val text: String, val isStreaming: Boolean = false)

data class PersonRef(val name: String, val email: String)

data class RoleProfile(
    val role: String?,
    val name: String,
    val email: String,
    val teacher: PersonRef?,
    val students: List<PersonRef>
)

private const val API_BASE = "https://silent-echo.xyz/ace-api"

private val apiClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .build()

suspend fun apiPostRaw(token: String, path: String, body: JSONObject): JSONObject? = withContext(Dispatchers.IO) {
    try {
        val req = Request.Builder()
            .url("$API_BASE$path")
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        apiClient.newCall(req).execute().use { r ->
            val raw = r.body?.string().orEmpty()
            Log.d("ACE_DEBUG", "POST $path -> ${r.code} ${raw.take(300)}")
            val o = if (raw.isBlank()) JSONObject() else try {
                JSONObject(raw)
            } catch (e: Exception) {
                JSONObject()
            }
            o.put("_status", r.code)
            o
        }
    } catch (e: Exception) {
        Log.e("ACE_DEBUG", "Ошибка запроса $path", e)
        null
    }
}

fun apiErrorText(o: JSONObject?): String {
    if (o == null) return "Ошибка сети"
    if (o.optInt("_status") == 401) return "Нужно войти заново"
    return when (val c = o.optString("error")) {
        "not_registered" -> "Аккаунт ещё не создан на сервере"
        "role_locked" -> "Роль уже выбрана, изменить нельзя"
        "invalid_role" -> "Некорректная роль"
        "teacher_not_found" -> "Учитель с такой почтой не найден"
        "already_connected" -> "У вас уже есть учитель"
        "not_student" -> "Сначала выберите роль «ученик»"
        "email_required" -> "Введите почту"
        "student_email_required" -> "Не указан ученик"
        "self" -> "Нельзя указать себя"
        "" -> "Готово"
        else -> "Ошибка: $c"
    }
}

suspend fun fetchRoleProfile(token: String): RoleProfile? {
    val o = apiPostRaw(token, "/profile", JSONObject()) ?: return null
    if (o.optInt("_status") != 200) {
        Log.w("ACE_DEBUG", "profile failed: ${o.optInt("_status")} ${o}")
        return null
    }
    val t = o.optJSONObject("teacher")?.let { PersonRef(it.optString("name"), it.optString("email")) }
    val arr = o.optJSONArray("students") ?: JSONArray()
    val list = ArrayList<PersonRef>()
    for (i in 0 until arr.length()) {
        val s = arr.getJSONObject(i)
        list.add(PersonRef(s.optString("name"), s.optString("email")))
    }
    val role = if (o.isNull("role")) null else o.optString("role").ifBlank { null }
    return RoleProfile(role, o.optString("name"), o.optString("email"), t, list)
}

suspend fun requestSetRole(token: String, role: String): String? {
    val o = apiPostRaw(token, "/set-role", JSONObject().put("role", role))
    return if (o != null && o.optInt("_status") == 200) null else apiErrorText(o)
}

suspend fun requestConnect(token: String, teacherEmail: String): String? {
    val o = apiPostRaw(token, "/connect", JSONObject().put("teacher_email", teacherEmail))
    return if (o != null && o.optInt("_status") == 200) null else apiErrorText(o)
}

suspend fun requestDisconnect(token: String, studentEmail: String?): String? {
    val body = JSONObject()
    if (studentEmail != null) body.put("student_email", studentEmail)
    val o = apiPostRaw(token, "/disconnect", body)
    return if (o != null && o.optInt("_status") == 200) null else apiErrorText(o)
}

class IOConsoleBridge(
    val onOutput: (String) -> Unit,
    val onInputRequest: () -> Unit
) {
    private var deferred: CompletableDeferred<String>? = null

    @Suppress("unused")
    fun printOutput(text: String) {
        runBlocking(Dispatchers.Main) { onOutput(text) }
    }

    @Suppress("unused")
    fun readInput(): String {
        val d = CompletableDeferred<String>()
        deferred = d
        runBlocking(Dispatchers.Main) { onInputRequest() }
        return runBlocking { d.await() }
    }

    fun submit(text: String) {
        deferred?.complete(text)
        deferred = null
    }
}

class MainActivity : ComponentActivity() {
    private var webView: WebView? = null
    private lateinit var auth: FirebaseAuth

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        auth = FirebaseAuth.getInstance()

        if (auth.currentUser == null) {
            auth.signInAnonymously().addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    Log.e("ACE_DEBUG", "Ошибка анонимного входа", task.exception)
                }
            }
        }

        val prefs = getSharedPreferences("ace_prefs", Context.MODE_PRIVATE)

        setContent {
            var currentScreen by remember { mutableStateOf("editor") }
            var showConsole by remember { mutableStateOf(false) }
            var consoleText by remember { mutableStateOf("") }
            var isRunning by remember { mutableStateOf(false) }
            var isWaitingForInput by remember { mutableStateOf(false) }
            var inputText by remember { mutableStateOf("") }
            var ioBridge by remember { mutableStateOf<IOConsoleBridge?>(null) }

            val messages = remember { mutableStateListOf<ChatMessage>() }
            val scope = rememberCoroutineScope()
            val focusManager = LocalFocusManager.current

            Scaffold(
                modifier = Modifier.fillMaxSize().imePadding(),
                floatingActionButton = {
                    if (currentScreen == "editor") {
                        FloatingActionButton(
                            onClick = {
                                val currentWebView = webView ?: return@FloatingActionButton
                                currentWebView.evaluateJavascript("btoa(unescape(encodeURIComponent(editor.getValue())));") { json ->
                                    try {
                                        val base64Str = JSONTokener(json).nextValue() as String
                                        val code = String(Base64.decode(base64Str, Base64.DEFAULT), Charsets.UTF_8)

                                        showConsole = true
                                        consoleText = ""
                                        isRunning = true
                                        isWaitingForInput = false

                                        val bridge = IOConsoleBridge(
                                            onOutput = { text -> consoleText += text },
                                            onInputRequest = { isWaitingForInput = true }
                                        )
                                        ioBridge = bridge

                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                try {
                                                    Python.getInstance().getModule("main").callAttr("run_code", code, bridge).toString()
                                                } catch (e: Exception) { "Ошибка Kotlin: ${e.message}" }
                                            }
                                            consoleText += "\n[ $res ]"
                                            isRunning = false
                                        }
                                    } catch (e: Exception) {
                                        showConsole = true
                                        consoleText = "Не удалось получить код"
                                    }
                                }
                            }
                        ) { Icon(Icons.Default.PlayArrow, contentDescription = "Запустить") }
                    }
                },
                bottomBar = {
                    NavigationBar {
                        NavigationBarItem(
                            selected = currentScreen == "editor",
                            onClick = { focusManager.clearFocus(); currentScreen = "editor" },
                            icon = { Icon(Icons.Default.PlayArrow, contentDescription = "Editor") },
                            label = { Text("Редактор") }
                        )
                        NavigationBarItem(
                            selected = currentScreen == "chat",
                            onClick = { focusManager.clearFocus(); currentScreen = "chat" },
                            icon = { Icon(Icons.Default.Send, contentDescription = "Chat") },
                            label = { Text("Ace") }
                        )
                        NavigationBarItem(
                            selected = currentScreen == "profile",
                            onClick = { focusManager.clearFocus(); currentScreen = "profile" },
                            icon = { Icon(Icons.Default.Person, contentDescription = "Profile") },
                            label = { Text("Профиль") }
                        )
                    }
                }
            ) { innerPadding ->
                Box(modifier = Modifier.padding(innerPadding).fillMaxSize()) {

                    EditorScreen(
                        modifier = Modifier.fillMaxSize()
                            .zIndex(if (currentScreen == "editor") 1f else 0f)
                            .alpha(if (currentScreen == "editor") 1f else 0f),
                        onWebViewCreated = {
                            webView = it
                            it.webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    val savedCode = prefs.getString("saved_code", "") ?: ""
                                    if (savedCode.isNotEmpty()) {
                                        val b64 = Base64.encodeToString(savedCode.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                                        view?.evaluateJavascript("loadCode('$b64');", null)
                                    }
                                }
                            }
                        }
                    )

                    ChatScreen(
                        modifier = Modifier.fillMaxSize()
                            .zIndex(if (currentScreen == "chat") 1f else 0f)
                            .alpha(if (currentScreen == "chat") 1f else 0f),
                        messages = messages,
                        onSend = { prompt ->
                            val currentWebView = webView ?: return@ChatScreen
                            messages.add(ChatMessage("user", prompt))
                            val aiResponseIndex = messages.size
                            messages.add(ChatMessage("ai", "...", isStreaming = true))

                            currentWebView.evaluateJavascript("btoa(unescape(encodeURIComponent(editor.getValue())));") { json ->
                                val code = try {
                                    val base64Str = JSONTokener(json).nextValue() as String
                                    String(Base64.decode(base64Str, Base64.DEFAULT), Charsets.UTF_8)
                                } catch (e: Exception) { "" }

                                val promptWithCode = "Мой текущий код:\n```python\n$code\n```\n\nМой вопрос: $prompt"

                                scope.launch {
                                    val token = auth.currentUser?.getIdToken(false)?.await()?.token ?: ""

                                    sendToAce(token, promptWithCode, code,
                                        onChunk = { chunk ->
                                            val currentText = messages[aiResponseIndex].text
                                            val newText = if (currentText == "...") chunk else currentText + chunk
                                            messages[aiResponseIndex] = ChatMessage("ai", newText, isStreaming = true)
                                        },
                                        onFinish = {
                                            val finalText = messages[aiResponseIndex].text
                                            messages[aiResponseIndex] = ChatMessage("ai", finalText, isStreaming = false)
                                        }
                                    )
                                }
                            }
                        }
                    )

                    ProfileScreen(
                        modifier = Modifier.fillMaxSize()
                            .zIndex(if (currentScreen == "profile") 1f else 0f)
                            .alpha(if (currentScreen == "profile") 1f else 0f),
                        auth = auth
                    )
                }
            }

            if (showConsole) {
                AlertDialog(
                    onDismissRequest = { if (!isRunning) showConsole = false },
                    title = { Text("Консоль") },
                    text = {
                        Column {
                            Box(modifier = Modifier.height(250.dp).verticalScroll(rememberScrollState())) {
                                Text(text = consoleText, fontFamily = FontFamily.Monospace)
                            }
                            if (isWaitingForInput) {
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedTextField(value = inputText, onValueChange = { inputText = it }, label = { Text("Ввод данных") })
                            }
                        }
                    },
                    confirmButton = {
                        if (isWaitingForInput) {
                            TextButton(onClick = {
                                val text = inputText
                                inputText = ""
                                consoleText += "$text\n"
                                isWaitingForInput = false
                                ioBridge?.submit(text)
                            }) { Text("Отправить") }
                        } else if (!isRunning) {
                            TextButton(onClick = { showConsole = false }) { Text("Закрыть") }
                        }
                    }
                )
            }
        }
    }

    override fun onPause() {
        super.onPause()
        webView?.evaluateJavascript("btoa(unescape(encodeURIComponent(editor.getValue())));") { json ->
            try {
                val base64Str = JSONTokener(json).nextValue() as String
                val code = String(Base64.decode(base64Str, Base64.DEFAULT), Charsets.UTF_8)
                getSharedPreferences("ace_prefs", Context.MODE_PRIVATE).edit().putString("saved_code", code).apply()
            } catch (e: Exception) { }
        }
    }

    override fun onDestroy() {
        webView?.destroy()
        webView = null
        super.onDestroy()
    }
}

@Composable
fun ProfileScreen(modifier: Modifier = Modifier, auth: FirebaseAuth) {
    var user by remember { mutableStateOf(auth.currentUser) }
    var name by remember { mutableStateOf(user?.displayName ?: "") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    var showAuthDialog by remember { mutableStateOf(false) }
    var isLoginMode by remember { mutableStateOf(false) } // Если false - регистрация, если true - вход

    var errorMsg by remember { mutableStateOf<String?>(null) }
    var isLoading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(showAuthDialog) {
        if (!showAuthDialog) {
            email = ""
            password = ""
        }
    }

    var profile by remember { mutableStateOf<RoleProfile?>(null) }
    var roleBusy by remember { mutableStateOf(false) }
    var roleMsg by remember { mutableStateOf<String?>(null) }
    var profileVersion by remember { mutableStateOf(0) }

    LaunchedEffect(user?.uid, user?.isAnonymous, profileVersion) {
        val u = user
        if (u == null || u.isAnonymous) {
            profile = null
            return@LaunchedEffect
        }
        val t = auth.currentUser?.getIdToken(false)?.await()?.token
        profile = if (t == null) null else fetchRoleProfile(t)
    }

    fun runRoleAction(block: suspend (String) -> String?) {
        roleBusy = true
        roleMsg = null
        scope.launch {
            val t = auth.currentUser?.getIdToken(false)?.await()?.token
            val err = if (t == null) "Нужно войти заново" else block(t)
            roleMsg = err
            if (t != null) profile = fetchRoleProfile(t)
            roleBusy = false
        }
    }

    fun updateServerProfile(email: String?, displayName: String?) {
        if (email == null) return
        scope.launch {
            try {
                val token = auth.currentUser?.getIdToken(true)?.await()?.token
                Log.d("ACE_DEBUG", "Токен для профиля получен: ${token != null}, длина: ${token?.length}")

                if (token == null) {
                    Log.e("ACE_DEBUG", "Токен равен null!")
                    return@launch
                }

                // ПЕРЕНОСИМ СЕТЕВОЙ ЗАПРОС В ФОНОВЫЙ ПОТОК
                withContext(Dispatchers.IO) {
                    val client = OkHttpClient()
                    val json = JSONObject().apply {
                        put("email", email)
                        put("name", displayName ?: "")
                    }
                    val request = Request.Builder()
                        .url("https://silent-echo.xyz/ace-api/update-profile")
                        .header("Authorization", "Bearer $token")
                        .post(json.toString().toRequestBody("application/json".toMediaType()))
                        .build()

                    val response = client.newCall(request).execute()
                    Log.d("ACE_DEBUG", "Ответ от /update-profile: ${response.code}")
                    response.close()
                }
                profileVersion++

            } catch (e: Exception) {
                Log.e("ACE_DEBUG", "Ошибка обновления профиля", e)
            }
        }
    }

    Column(modifier = modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(modifier = Modifier.height(32.dp))
        Text("Профиль", style = MaterialTheme.typography.headlineMedium)
        Spacer(modifier = Modifier.height(16.dp))

        if (user?.isAnonymous == true) {
            Text("Вы используете анонимный аккаунт.")
            Text("Создайте аккаунт, чтобы не потерять историю.")
            Spacer(modifier = Modifier.height(16.dp))
            Button(onClick = {
                isLoginMode = false
                errorMsg = null
                showAuthDialog = true
            }) { Text("Создать аккаунт") }

            TextButton(onClick = {
                isLoginMode = true
                errorMsg = null
                showAuthDialog = true
            }) { Text("У меня уже есть аккаунт") }

        } else {
            Text("Вы вошли как: ${user?.displayName ?: "Без имени"}")
            Text("Почта: ${user?.email}")

            RoleSection(
                profile = profile,
                busy = roleBusy,
                message = roleMsg,
                onSetRole = { r -> runRoleAction { t -> requestSetRole(t, r) } },
                onConnect = { m ->
                    if (m.isBlank()) roleMsg = "Введите почту учителя"
                    else runRoleAction { t -> requestConnect(t, m) }
                },
                onDisconnect = { m -> runRoleAction { t -> requestDisconnect(t, m) } },
                onReload = { profileVersion++ }
            )

            Spacer(modifier = Modifier.height(16.dp))
            Button(onClick = {
                auth.signOut()
                auth.signInAnonymously().addOnCompleteListener {
                    user = auth.currentUser
                    name = ""
                    errorMsg = null
                    profile = null
                    roleMsg = null
                }
            }) {
                Text("Выйти")
            }
        }

        if (errorMsg != null) {
            Text(errorMsg!!, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
        }
    }

    if (showAuthDialog) {
        AlertDialog(
            onDismissRequest = { if (!isLoading) showAuthDialog = false },
            title = { Text(if (isLoginMode) "Вход" else "Создание аккаунта") },
            text = {
                Column {
                    if (!isLoginMode) {
                        OutlinedTextField(
                            value = name, onValueChange = { name = it },
                            label = { Text("Ваше имя") }, modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    OutlinedTextField(
                        value = email, onValueChange = { email = it },
                        label = { Text("Email") }, modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = password, onValueChange = { password = it },
                        label = { Text("Пароль") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                if (isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                } else {
                    TextButton(onClick = {
                        if (email.isBlank() || password.isBlank()) {
                            errorMsg = "Заполните все поля"
                            return@TextButton
                        }
                        isLoading = true
                        errorMsg = null
                        val credential = EmailAuthProvider.getCredential(email, password)

                        if (isLoginMode) {
                            // Вход существующего пользователя
                            auth.signInWithCredential(credential).addOnCompleteListener { task ->
                                isLoading = false
                                if (task.isSuccessful) {
                                    user = auth.currentUser
                                    showAuthDialog = false
                                    updateServerProfile(user?.email, user?.displayName)
                                } else {
                                    errorMsg = task.exception?.message
                                }
                            }
                        } else {
                            // Создание нового пользователя
                            // Внимание: linkWithCredential свяжет текущий анонимный аккаунт с новой почтой!
                            auth.currentUser?.linkWithCredential(credential)?.addOnCompleteListener { task ->
                                if (task.isSuccessful) {
                                    // Если привязка успешна, обновляем имя
                                    val profileUpdates = UserProfileChangeRequest.Builder()
                                        .setDisplayName(name).build()
                                    auth.currentUser?.updateProfile(profileUpdates)?.addOnCompleteListener {
                                        isLoading = false
                                        user = auth.currentUser
                                        showAuthDialog = false
                                        updateServerProfile(user?.email, user?.displayName)
                                    }
                                } else {
                                    // Если почта занята, пробуем просто войти под ней
                                    if (task.exception?.message?.contains("already in use") == true) {
                                        auth.signInWithCredential(credential).addOnCompleteListener { signInTask ->
                                            isLoading = false
                                            if (signInTask.isSuccessful) {
                                                user = auth.currentUser
                                                showAuthDialog = false
                                                updateServerProfile(user?.email, user?.displayName)
                                            } else {
                                                errorMsg = "Ошибка: неверный пароль или почта занята."
                                            }
                                        }
                                    } else {
                                        isLoading = false
                                        errorMsg = task.exception?.message
                                    }
                                }
                            }
                        }
                    }) { Text(if (isLoginMode) "Войти" else "Создать") }
                }
            },
            dismissButton = {
                TextButton(onClick = { if (!isLoading) showAuthDialog = false }) { Text("Отмена") }
            }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun EditorScreen(modifier: Modifier = Modifier, onWebViewCreated: (WebView) -> Unit) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            object : WebView(context) {
                override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
                    val connection = super.onCreateInputConnection(outAttrs)
                    outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    return connection
                }
            }.apply {
                setBackgroundColor(android.graphics.Color.WHITE)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = true
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                        Log.d("ACE_DEBUG", "JS: ${msg.message()}"); return true
                    }
                }
                val html = context.assets.open("editor.html").bufferedReader().use { it.readText() }
                loadDataWithBaseURL("file:///android_asset/", html, "text/html", "UTF-8", null)
                onWebViewCreated(this)
            }
        }
    )
}

@Composable
fun ChatScreen(modifier: Modifier = Modifier, messages: List<ChatMessage>, onSend: (String) -> Unit) {
    var inputText by remember { mutableStateOf("") }
    Column(modifier = modifier) {
        LazyColumn(modifier = Modifier.weight(1f).padding(8.dp), reverseLayout = false) {
            items(messages) { msg ->
                val isUser = msg.role == "user"
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
                ) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = if (isUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer),
                        modifier = Modifier.widthIn(max = 340.dp)
                    ) {
                        Text(text = msg.text, modifier = Modifier.padding(12.dp), fontFamily = if (isUser) FontFamily.Default else FontFamily.Monospace)
                    }
                }
            }
        }
        Row(modifier = Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = inputText, onValueChange = { inputText = it }, modifier = Modifier.weight(1f), placeholder = { Text("Спроси Ace...") }, maxLines = 4)
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(onClick = { if (inputText.isNotBlank()) { onSend(inputText.trim()); inputText = "" } }) {
                Icon(Icons.Default.Send, contentDescription = "Send")
            }
        }
    }
}

suspend fun sendToAce(token: String, prompt: String, code: String, onChunk: (String) -> Unit, onFinish: () -> Unit) {
    withContext(Dispatchers.IO) {
        try {
            val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
            val json = JSONObject().apply {
                put("prompt", prompt); put("filename", "main.py"); put("code", code)
            }

            val request = Request.Builder()
                .url("https://silent-echo.xyz/ace-api/")
                .header("Authorization", "Bearer $token")
                .post(json.toString().toRequestBody("application/json".toMediaType())).build()

            val response = client.newCall(request).execute()
            if (!response.isSuccessful) {
                withContext(Dispatchers.Main) { onChunk("\n[Ошибка сервера: ${response.code}]"); onFinish() }
                return@withContext
            }

            val reader = response.body?.charStream()?.buffered() ?: return@withContext
            val fullText = StringBuilder()
            var usageJson = ""
            var line = reader.readLine()

            while (line != null) {
                if (line.startsWith("data: ")) {
                    val data = line.substring(6)
                    if (data != "[DONE]") {
                        try {
                            val obj = JSONObject(data)
                            val candidates = obj.optJSONArray("candidates")
                            if (candidates != null && candidates.length() > 0) {
                                val text = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)?.optString("text") ?: ""
                                if (text.isNotEmpty()) {
                                    fullText.append(text)
                                    withContext(Dispatchers.Main) { onChunk(text) }
                                }
                            }
                            if (obj.has("usageMetadata")) usageJson = obj.getJSONObject("usageMetadata").toString()
                        } catch (e: Exception) { }
                    }
                }
                line = reader.readLine()
            }

            val saveJson = JSONObject().apply {
                put("text", fullText.toString())
                if (usageJson.isNotEmpty()) put("usage", JSONObject(usageJson))
                put("duration_ms", 0)
            }
            val saveReq = Request.Builder()
                .url("https://silent-echo.xyz/ace-api/save")
                .header("Authorization", "Bearer $token")
                .post(saveJson.toString().toRequestBody("application/json".toMediaType())).build()
            client.newCall(saveReq).execute().close()

            withContext(Dispatchers.Main) { onFinish() }

        } catch (e: Exception) {
            withContext(Dispatchers.Main) { onChunk("\n[Ошибка сети: ${e.message}]"); onFinish() }
        }
    }
}

@Composable
fun RoleSection(
    profile: RoleProfile?,
    busy: Boolean,
    message: String?,
    onSetRole: (String) -> Unit,
    onConnect: (String) -> Unit,
    onDisconnect: (String?) -> Unit,
    onReload: () -> Unit
) {
    var pendingRole by remember { mutableStateOf<String?>(null) }
    var showTeacherInput by remember { mutableStateOf(false) }
    var teacherInput by remember { mutableStateOf("") }

    Spacer(modifier = Modifier.height(8.dp))
    Divider()
    Spacer(modifier = Modifier.height(12.dp))

    if (profile == null) {
        Text("Роль не загружена")
        TextButton(onClick = onReload) { Text("Обновить") }
    } else {
        when (profile.role) {
            null -> {
                Text("Профиль ещё не создан на сервере")
                TextButton(onClick = onReload) { Text("Обновить") }
            }

            "user" -> {
                Text("Выберите роль:")
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { pendingRole = "teacher" }, enabled = !busy) { Text("Учитель") }
                    Button(onClick = { pendingRole = "student" }, enabled = !busy) { Text("Ученик") }
                }
            }

            "student" -> {
                val teacher = profile.teacher
                Text("Роль: ученик")
                if (teacher == null) {
                    Text("Учитель не выбран")
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = { teacherInput = ""; showTeacherInput = true }, enabled = !busy) {
                        Text("Ввести почту учителя")
                    }
                } else {
                    Text("Учитель: ${teacher.name}")
                    Text(teacher.email, style = MaterialTheme.typography.bodySmall)
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(onClick = { onDisconnect(null) }, enabled = !busy) { Text("Отвязаться") }
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(onClick = { pendingRole = "teacher" }, enabled = !busy) {
                    Text("Сменить роль на учителя")
                }
                TextButton(onClick = { pendingRole = "user" }, enabled = !busy) {
                    Text("Стать обычным пользователем")
                }
            }

            "teacher" -> {
                Text("Роль: учитель")
                Text("Ученики: ${profile.students.size}")
                Column(modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                    profile.students.forEach { s ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(s.name)
                                Text(s.email, style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton(onClick = { onDisconnect(s.email) }, enabled = !busy) { Text("Отвязать") }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(onClick = { pendingRole = "student" }, enabled = !busy) {
                    Text("Сменить роль на ученика")
                }
                TextButton(onClick = { pendingRole = "user" }, enabled = !busy) {
                    Text("Стать обычным пользователем")
                }
            }
        }
    }

    if (busy) {
        Spacer(modifier = Modifier.height(8.dp))
        CircularProgressIndicator(modifier = Modifier.size(20.dp))
    }
    if (message != null) {
        Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
    }

    if (pendingRole != null) {
        val roleName = when (pendingRole) {
            "teacher" -> "учитель"
            "student" -> "ученик"
            else -> "обычный пользователь"
        }
        val currentRole = profile?.role
        val changing = currentRole == "student" || currentRole == "teacher"
        AlertDialog(
            onDismissRequest = { pendingRole = null },
            title = { Text("Подтверждение") },
            text = {
                Text(
                    if (changing) "Сменить роль на «$roleName»? Все текущие связи будут удалены."
                    else "Выбрать роль «$roleName»?"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val r = pendingRole
                    pendingRole = null
                    if (r != null) onSetRole(r)
                }) { Text("Да") }
            },
            dismissButton = { TextButton(onClick = { pendingRole = null }) { Text("Отмена") } }
        )
    }

    if (showTeacherInput) {
        AlertDialog(
            onDismissRequest = { showTeacherInput = false },
            title = { Text("Почта учителя") },
            text = {
                Column {
                    OutlinedTextField(
                        value = teacherInput,
                        onValueChange = { teacherInput = it },
                        label = { Text("teacher@mail.com") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val m = teacherInput.trim()
                    showTeacherInput = false
                    onConnect(m)
                }) { Text("Связаться") }
            },
            dismissButton = { TextButton(onClick = { showTeacherInput = false }) { Text("Отмена") } }
        )
    }
}
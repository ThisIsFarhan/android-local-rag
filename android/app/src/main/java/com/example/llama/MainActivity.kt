package com.example.llama

import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Debug
import android.provider.OpenableColumns
import android.util.Log
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var statusTv: TextView
    private lateinit var ragSwitch: MaterialSwitch
    private lateinit var messagesRv: RecyclerView
    private lateinit var userInputEt: EditText
    private lateinit var userActionFab: FloatingActionButton

    private lateinit var engine: InferenceEngine
    private var generationJob: Job? = null

    private var isModelReady = false
    private val messages = mutableListOf<Message>()
    private val messageAdapter = MessageAdapter(messages)

    // The knowledge base: app/src/main/assets/corpus.txt
    private val index by lazy {
        val document = assets.open("corpus.txt").bufferedReader().use { it.readText() }
        Bm25(splitIntoChunks(document))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Light system bars with dark icons, whatever the phone's theme is
        val bars = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        setContentView(R.layout.activity_main)
        onBackPressedDispatcher.addCallback { Log.w(TAG, "Ignore back press for simplicity") }

        statusTv = findViewById(R.id.gguf)
        ragSwitch = findViewById(R.id.rag_switch)
        messagesRv = findViewById(R.id.messages)
        messagesRv.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesRv.adapter = messageAdapter
        userInputEt = findViewById(R.id.user_input)
        userActionFab = findViewById(R.id.fab)

//        ragSwitch.text = "BM25 retrieval (${index.size} chunks)"
        ragSwitch.text = "BM25 retrieval"

        lifecycleScope.launch(Dispatchers.Default) {
            engine = AiChat.getInferenceEngine(applicationContext)
        }

        userActionFab.setOnClickListener {
            if (isModelReady) handleUserInput() else getContent.launch(arrayOf("*/*"))
        }
    }

    private val getContent = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { loadSelectedModel(it) }
    }

    /** Copy the chosen GGUF into app storage (once), then load it. */
    private fun loadSelectedModel(uri: Uri) {
        userActionFab.isEnabled = false

        lifecycleScope.launch {
            try {
                // Use the real file name, so Q4 and Q8 files stay separate
                val name = displayName(uri)
                require(name.endsWith(".gguf", ignoreCase = true)) { "Please pick a .gguf file" }

                statusTv.text = "Copying $name ..."
                val file = withContext(Dispatchers.IO) { copyToAppStorage(uri, name) }

                statusTv.text = "Loading $name ..."
                val start = System.nanoTime()
                engine.loadModel(file.path)
                val seconds = (System.nanoTime() - start) / 1e9

                statusTv.text = "%s\n%.0f MB | loaded in %.1f s | on-device, llama.cpp"
                    .format(name, file.length() / 1e6, seconds)
                isModelReady = true
                userInputEt.hint = "Ask about the documents"
                userInputEt.isEnabled = true
                userActionFab.setImageResource(R.drawable.outline_send_24)
            } catch (e: Exception) {
                Log.e(TAG, "Could not load model", e)
                statusTv.text = "Could not load model: ${e.message}"
                runCatching { engine.cleanUp() }   // reset the engine's error state
            } finally {
                userActionFab.isEnabled = true
            }
        }
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            ?: "model.gguf"

    private fun copyToAppStorage(uri: Uri, name: String): File {
        val directory = File(filesDir, "models").apply { mkdirs() }
        val target = File(directory, name)
        if (!target.exists()) {
            // Copy to a temporary file first, so a half-finished copy is never loaded
            val partial = File(directory, "$name.part")
            val input = requireNotNull(contentResolver.openInputStream(uri)) { "Cannot open file" }
            input.use { source -> partial.outputStream().use { source.copyTo(it) } }
            check(partial.renameTo(target)) { "Cannot save model" }
        }
        return target
    }

    private fun handleUserInput() {
        val question = userInputEt.text.toString().trim()
        if (question.isEmpty()) {
            Toast.makeText(this, "Input message is empty!", Toast.LENGTH_SHORT).show()
            return
        }

        // 1. Retrieve
        val useRag = ragSwitch.isChecked
        val searchStart = System.nanoTime()
        val hits = if (useRag) index.search(question) else emptyList()
        val searchMs = (System.nanoTime() - searchStart) / 1e6

        userInputEt.text = null
        addMessage(question, isUser = true)
        addMessage("...", isUser = false)

        if (useRag && hits.isEmpty()) {
            updateReply("No matching text in the documents.")
            return
        }

        // 2. Augment
        val prompt = buildPrompt(question, hits)
        val sources = if (useRag) {
            "Sources:\n" + hits.joinToString("\n") { (chunk, score) ->
                "  #%d (%.2f) %s...".format(chunk.id, score, chunk.text.take(45))
            }
        } else {
            "Retrieval off"
        }

        userInputEt.isEnabled = false
        userActionFab.isEnabled = false
        ragSwitch.isEnabled = false

        // 3. Generate
        generationJob = lifecycleScope.launch {
            val reply = StringBuilder()
            try {
                engine.resetChat()   // every question starts with an empty history
                val start = System.nanoTime()
                var first = 0L
                var count = 0

                engine.sendUserPrompt(prompt, predictLength = 256).collect { token ->
                    if (count++ == 0) first = System.nanoTime()
                    reply.append(token)
                    updateReply(visibleText(reply.toString()))
                }

                val end = System.nanoTime()
                val answer = visibleText(reply.toString())
                val stats = if (count > 1) {
                    metrics(prompt, searchMs, start, first, end, count)
                } else {
                    "No tokens to measure"
                }
                Log.i(TAG, "$question | rag=$useRag | ${hits.map { it.first.id }} | ${stats.replace("\n", " | ")}")
                //updateReply("$answer\n\n$sources\n\n$stats")
                updateReply("$answer\n\n$stats")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Generation failed", e)
                updateReply("Generation failed: ${e.message}")
            } finally {
                userInputEt.isEnabled = true
                userActionFab.isEnabled = true
                ragSwitch.isEnabled = true
            }
        }
    }

    /** Performance of one reply. "Tokens" are streamed pieces, so treat them as approximate. */
    private fun metrics(
        prompt: String, searchMs: Double, start: Long, first: Long, end: Long, count: Int
    ): String {
        val ttft = (first - start) / 1e9
        val decode = (end - first) / 1e9
        val total = searchMs / 1e3 + (end - start) / 1e9
        val speed = (count - 1) / decode

        val memory = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        val ramMb = memory.totalPss / 1024

        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tempC = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0

        return ("--- Metrics ---\n" +
            "Retrieval: %.1f ms\n" +
            "TTFT: %.2f s\n" +
            "Decode: %.1f tokens/s (%.0f ms/token)\n" +
            "Output: %d tokens in %.2f s\n" +
            "Total: %.2f s\n" +
            "Combined Prompt: %d characters\n" +
            "App RAM: %d MB | Battery: %.1f C")
            .format(searchMs, ttft, speed, 1000 / speed, count, decode, total, prompt.length, ramMb, tempC)
    }

    private fun buildPrompt(question: String, hits: List<Pair<Chunk, Double>>): String {
        // "/no_think" is specific to Qwen3
        if (hits.isEmpty()) return "$question /no_think"
        val context = hits.joinToString("\n---\n") { it.first.text }
        return "Answer using only the context. If the answer is not there, say you don't know.\n\n" +
            "Context:\n$context\n\nQuestion: $question /no_think"
    }

    /** Qwen3 can emit empty <think> tags even with /no_think; hide them. */
    private fun visibleText(raw: String): String =
        raw.replace(Regex("<think>[\\s\\S]*?(</think>|$)"), "").trim()

    private fun addMessage(text: String, isUser: Boolean) {
        messages.add(Message(UUID.randomUUID().toString(), text, isUser))
        messageAdapter.notifyItemInserted(messages.lastIndex)
        messagesRv.scrollToPosition(messages.lastIndex)
    }

    private fun updateReply(text: String) {
        messages[messages.lastIndex] = messages.last().copy(content = text)
        messageAdapter.notifyItemChanged(messages.lastIndex)
        messagesRv.scrollToPosition(messages.lastIndex)
    }

    override fun onStop() {
        generationJob?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        if (::engine.isInitialized) engine.destroy()
        super.onDestroy()
    }

    companion object {
        private val TAG = MainActivity::class.java.simpleName
    }
}


package com.nessa.zuela

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nessa.zuela.brain.AiProvider
import com.nessa.zuela.brain.AssistantBrain
import com.nessa.zuela.brain.CommandProcessor
import com.nessa.zuela.brain.Personality
import com.nessa.zuela.data.ZuelaStore
import com.nessa.zuela.speech.SpeechRecognizerManager
import com.nessa.zuela.speech.TextToSpeechManager
import com.nessa.zuela.wake.WakeWordService
import kotlinx.coroutines.launch

class ZuelaViewModel(app: Application) : AndroidViewModel(app) {

    data class ChatMessage(
        val fromUser: Boolean,
        val text: String
    )

    enum class Status {
        IDLE,
        LISTENING,
        THINKING,
        SPEAKING
    }

    private val store = ZuelaStore(app)

    val messages = mutableStateListOf<ChatMessage>()

    var status by mutableStateOf(Status.IDLE)
        private set

    var wakeWordEnabled by mutableStateOf(store.wakeEnabled())
        private set

    // ---------- Settings surfaced to the UI ----------

    var aiProvider by mutableStateOf(store.aiProvider())
        private set

    var groqApiKeySet by mutableStateOf(
        store.hasApiKey(AiProvider.GROQ)
    )
        private set

    var claudeApiKeySet by mutableStateOf(
        store.hasApiKey(AiProvider.CLAUDE)
    )
        private set

    var personality by mutableStateOf(store.personality())
        private set

    var wakeWord by mutableStateOf(store.wakeWord())
        private set

    var conversationMode by mutableStateOf(store.conversationMode())
        private set

    var memoryCount by mutableIntStateOf(store.memoryFacts().size)
        private set

    // ---------- Assistant components ----------

    private val speech = SpeechRecognizerManager(app)

    private val tts = TextToSpeechManager(app)

    private val commands = CommandProcessor(app, store)

    private val brain = AssistantBrain(
        apiKeyProvider = { provider ->
            store.apiKey(provider)
        },
        providerProvider = {
            store.aiProvider()
        },
        contextProvider = {
            store.systemContext()
        },
    )

    init {
        messages.add(
            ChatMessage(
                fromUser = false,
                text = "Hi Nessa! I'm Zuela. Tap the mic and ask me anything — the time, " +
                    "\"open WhatsApp\", \"call Mum\", \"set an alarm for 7 am\", \"remember that " +
                    "I love jollof rice\", or any question at all. Turn on Conversation mode in " +
                    "settings and I'll keep listening so you don't have to tap each time."
            )
        )
    }

    // ---------- Microphone ----------

    fun onMicTap() {
        when (status) {
            Status.LISTENING -> {
                speech.stop()
                status = Status.IDLE
            }

            // Barge-in: interrupt speech and start listening immediately.
            Status.SPEAKING -> {
                tts.stop()
                startListening()
            }

            Status.IDLE -> startListening()

            Status.THINKING -> Unit
        }
    }

    private fun startListening(auto: Boolean = false) {
        tts.stop()
        status = Status.LISTENING

        speech.startListening(
            onResult = { heard ->
                handleUtterance(heard)
            },
            onError = { message ->
                status = Status.IDLE

                // In hands-free mode, don't spam "I didn't hear anything".
                if (!auto) {
                    messages.add(
                        ChatMessage(
                            fromUser = false,
                            text = message
                        )
                    )
                }
            }
        )
    }

    // ---------- Message handling ----------

    private fun handleUtterance(text: String) {
        messages.add(
            ChatMessage(
                fromUser = true,
                text = text
            )
        )

        status = Status.THINKING

        viewModelScope.launch {
            val reply = commands.handle(text) ?: brain.ask(text)

            memoryCount = store.memoryFacts().size

            messages.add(
                ChatMessage(
                    fromUser = false,
                    text = reply
                )
            )

            status = Status.SPEAKING

            tts.speak(reply) {
                if (status == Status.SPEAKING) {
                    status = Status.IDLE

                    // Conversation mode: keep the exchange going hands-free.
                    if (conversationMode) {
                        startListening(auto = true)
                    }
                }
            }
        }
    }

    // ---------- AI provider and API keys ----------

    fun selectAiProvider(provider: AiProvider) {
        store.setAiProvider(provider)
        aiProvider = provider
    }

    fun saveApiKey(provider: AiProvider, key: String) {
        if (key.isBlank()) return

        store.setApiKey(provider, key)

        when (provider) {
            AiProvider.GROQ -> {
                groqApiKeySet = store.hasApiKey(provider)
            }

            AiProvider.CLAUDE -> {
                claudeApiKeySet = store.hasApiKey(provider)
            }
        }
    }

    fun hasApiKey(provider: AiProvider): Boolean {
        return when (provider) {
            AiProvider.GROQ -> groqApiKeySet
            AiProvider.CLAUDE -> claudeApiKeySet
        }
    }

    // ---------- Personality ----------

    fun selectPersonality(p: Personality) {
        store.setPersonality(p)
        personality = p
    }

    // ---------- Wake word ----------

    fun selectWakeWord(token: String) {
        store.setWakeWord(token)
        wakeWord = store.wakeWord()
    }

    // ---------- Conversation mode ----------

    fun updateConversationMode(enabled: Boolean) {
        store.setConversationMode(enabled)
        conversationMode = enabled

        if (!enabled && status == Status.LISTENING) {
            speech.stop()
            status = Status.IDLE
        }
    }

    // ---------- Memory ----------

    fun clearMemory() {
        store.clearMemory()
        memoryCount = 0
    }

    // ---------- Background wake service ----------

    /**
     * The wake-word service only runs while the app is in the background.
     * MainActivity starts it in onPause and stops it in onResume, so the
     * in-app mic and background listener never fight over the microphone.
     */
    fun toggleWakeWord(enabled: Boolean) {
        wakeWordEnabled = enabled
        store.setWakeEnabled(enabled)

        if (!enabled) {
            WakeWordService.stop(getApplication<Application>())
        }
    }

    // ---------- Cleanup ----------

    override fun onCleared() {
        speech.destroy()
        tts.shutdown()
        super.onCleared()
    }
}

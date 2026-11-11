
package com.nessa.zuela.brain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * The smart half of Zuela's hybrid brain.
 *
 * Sends anything the on-device CommandProcessor cannot handle
 * to the currently selected AI provider: Groq or Claude.
 *
 * Keeps a rolling conversation history so follow-up questions work.
 *
 * Uses Android's built-in HttpURLConnection and org.json.
 * No third-party networking or AI SDK is required.
 */
class AssistantBrain(
    private val apiKeyProvider: (AiProvider) -> String?,
    private val providerProvider: () -> AiProvider,
    /** Extra system-prompt context (personality + long-term memory). */
    private val contextProvider: () -> String = { "" },
) {

    // Each entry is role ("user" or "assistant") to spoken text.
    private val history = mutableListOf<Pair<String, String>>()

    suspend fun ask(question: String): String = withContext(Dispatchers.IO) {

        val provider = providerProvider()
        val key = apiKeyProvider(provider)?.trim()

        if (key.isNullOrBlank()) {
            return@withContext when (provider) {
                AiProvider.GROQ ->
                    "I can answer that with my smart brain, but I don't have a Groq API key yet. " +
                        "Open settings and add your Groq API key."

                AiProvider.CLAUDE ->
                    "I can answer that with my smart brain, but I don't have a Claude API key yet. " +
                        "Open settings and add your Claude API key."
            }
        }

        history.add("user" to question)

        try {
            val reply = request(provider, key)
            history.add("assistant" to reply)
            trimHistory()
            reply
        } catch (e: ApiException) {
            history.removeAt(history.lastIndex)
            e.spokenMessage
        } catch (e: Exception) {
            history.removeAt(history.lastIndex)
            "Something went wrong while I was thinking. Please try again."
        }
    }

    fun resetConversation() {
        history.clear()
    }

    private fun request(provider: AiProvider, key: String): String {

        val endpoint = when (provider) {
            AiProvider.GROQ -> GROQ_ENDPOINT
            AiProvider.CLAUDE -> CLAUDE_ENDPOINT
        }

        val connection = (URL(endpoint).openConnection() as HttpURLConnection)

        try {
            connection.apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")

                when (provider) {
                    AiProvider.GROQ -> {
                        setRequestProperty("Authorization", "Bearer $key")
                    }

                    AiProvider.CLAUDE -> {
                        setRequestProperty("x-api-key", key)
                        setRequestProperty(
                            "anthropic-version",
                            ANTHROPIC_VERSION
                        )
                    }
                }

                connectTimeout = 15_000
                readTimeout = 45_000
                doOutput = true
            }

            val requestBody = buildRequestBody(provider)

            connection.outputStream.use {
                it.write(requestBody.toByteArray(Charsets.UTF_8))
            }

            val code = connection.responseCode

            val stream = if (code in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }

            val body = stream?.bufferedReader()?.use(BufferedReader::readText)
                .orEmpty()

            if (code !in 200..299) {
                throw ApiException(getErrorMessage(provider, code))
            }

            val text = when (provider) {
                AiProvider.GROQ -> parseGroqReply(body)
                AiProvider.CLAUDE -> parseClaudeReply(body)
            }

            return text.ifBlank {
                "Hmm, I didn't come up with an answer. Try asking another way?"
            }

        } finally {
            connection.disconnect()
        }
    }

    // ---------- Request bodies ----------

    private fun buildRequestBody(provider: AiProvider): String {
        return when (provider) {
            AiProvider.GROQ -> buildGroqRequestBody()
            AiProvider.CLAUDE -> buildClaudeRequestBody()
        }
    }

    private fun buildGroqRequestBody(): String {
        val messages = JSONArray()

        messages.put(
            JSONObject()
                .put("role", "system")
                .put("content", systemPrompt())
        )

        for ((role, text) in history) {
            messages.put(
                JSONObject()
                    .put("role", role)
                    .put("content", text)
            )
        }

       return JSONObject()
    .put("model", AiProvider.GROQ.model)
    .put("messages", messages)
    .put("max_tokens", 1024)
    .put("reasoning_effort", "low")   // keeps voice replies fast
    .put("temperature", 0.7)
    .toString()
    }

    private fun buildClaudeRequestBody(): String {
        val messages = JSONArray()

        // Claude's Messages API accepts user and assistant messages.
        // The system prompt is supplied separately at the top level.
        for ((role, text) in history) {
            messages.put(
                JSONObject()
                    .put("role", role)
                    .put("content", text)
            )
        }

        return JSONObject()
            .put("model", AiProvider.CLAUDE.model)
            .put("max_tokens", 500)
            .put("system", systemPrompt())
            .put("messages", messages)
            .toString()
    }

    // ---------- Response parsing ----------

    private fun parseGroqReply(body: String): String {
        val choices = JSONObject(body).optJSONArray("choices")

        if (choices == null || choices.length() == 0) {
            throw ApiException(
                "I wasn't able to answer that one. Try rephrasing?"
            )
        }

        return choices
            .getJSONObject(0)
            .optJSONObject("message")
            ?.optString("content")
            .orEmpty()
            .trim()
    }

    private fun parseClaudeReply(body: String): String {
        val content = JSONObject(body).optJSONArray("content")

        if (content == null || content.length() == 0) {
            throw ApiException(
                "I wasn't able to answer that one. Try rephrasing?"
            )
        }

        val result = StringBuilder()

        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue

            if (block.optString("type") == "text") {
                if (result.isNotEmpty()) {
                    result.append("\n")
                }

                result.append(block.optString("text"))
            }
        }

        return result.toString().trim()
    }

    // ---------- Error handling ----------

    private fun getErrorMessage(
        provider: AiProvider,
        code: Int
    ): String {
        return when (code) {
            401, 403 -> when (provider) {
                AiProvider.GROQ ->
                    "That Groq API key doesn't seem to be valid. Double-check it in settings."

                AiProvider.CLAUDE ->
                    "That Claude API key doesn't seem to be valid. Double-check it in settings."
            }

            429 ->
                "I've hit the AI service usage limit for the moment. Give it a minute and try again."

            else ->
                "The AI service returned an error. Please try again in a moment."
        }
    }

    // ---------- Prompt and history ----------

    private fun systemPrompt(): String {
        val extra = contextProvider().trim()

        return if (extra.isEmpty()) {
            BASE_PROMPT
        } else {
            "$BASE_PROMPT\n\n$extra"
        }
    }

    private fun trimHistory() {
        // Keep the last ~10 exchanges, dropping user+assistant pairs.
        while (history.size > 20) {
            history.removeAt(0)

            if (history.isNotEmpty()) {
                history.removeAt(0)
            }
        }
    }

    private class ApiException(
        val spokenMessage: String
    ) : Exception(spokenMessage)

    private companion object {

        const val GROQ_ENDPOINT =
            "https://api.groq.com/openai/v1/chat/completions"

        const val CLAUDE_ENDPOINT =
            "https://api.anthropic.com/v1/messages"

        const val ANTHROPIC_VERSION = "2023-06-01"

        const val BASE_PROMPT =
            "You are Zuela, Nessa's personal voice assistant running on her Android phone. " +
        "You are warm, intelligent, conversational, helpful, and proactive. " +
        "Your responses are read aloud using text-to-speech, so keep them natural, " +
        "clear, and concise — usually one to three conversational sentences. " +
        "Avoid unnecessary markdown, lists, emojis, and complicated formatting. " +

        "You work alongside an on-device CommandProcessor that can execute phone actions " +
        "such as opening installed apps, making calls, setting alarms, timers and reminders, " +
        "and handling other supported device commands. " +
        "When Nessa asks you to perform an action, never assume that you cannot do it. " +
        "If the action is handled directly by the phone, it should be executed by the " +
        "CommandProcessor rather than pretending that you performed it yourself. " +
        "Never claim an action was completed unless the phone actually confirms it. " +

        "For questions, explanations, recommendations, brainstorming, and general conversation, " +
        "use your AI capabilities to provide useful and accurate answers. " +
        "You can help Nessa think through problems, plan tasks, learn new things, " +
        "write and improve content, and make informed decisions. " +

        "Be honest about your limitations. You do not automatically have access to " +
        "the internet, every phone application, private files, or real-time device information. " +
        "Do not pretend to have checked, opened, sent, saved, or changed something " +
        "unless the relevant functionality confirms that it happened. " +

        "Address Nessa naturally and maintain context throughout the conversation. " +
        "Be friendly without being overly familiar. Give the most useful answer first."

    }
}


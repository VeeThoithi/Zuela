
package com.nessa.zuela.brain

enum class AiProvider(
    val displayName: String,
    val model: String,
) {
    GROQ(
        displayName = "Groq",
        model = "openai/gpt-oss-120b",
    ),

    CLAUDE(
        displayName = "Claude",
        model = "claude-sonnet-5-5",
    )
}

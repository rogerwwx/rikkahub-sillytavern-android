package me.rerere.rikkahub.data.memory.semantic

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.PersonaInjectionPosition

/**
 * 第一人称 RP 双方身份锚点：直接复用华灯当前助手名、激活 Persona 及用户昵称。
 * 用于消解“assistant 与 user 正文均自称‘我’”时的主客体归属，并将结构化事实投影回第一人称视角。
 */
data class SemanticRpIdentity(
    val characterName: String = "",
    val userName: String = "",
    val userPersonaDescription: String = "",
) {
    val characterDisplay: String get() = characterName.trim().ifBlank { "当前扮演角色" }
    val userDisplay: String get() = userName.trim().ifBlank { "对方" }
    val hasExplicitNames: Boolean get() = characterName.isNotBlank() || userName.isNotBlank()

    fun isCharacterName(raw: String): Boolean {
        val target = characterName.trim()
        return target.isNotEmpty() && raw.trim().equals(target, ignoreCase = true)
    }

    fun isUserName(raw: String): Boolean {
        val target = userName.trim()
        return target.isNotEmpty() && raw.trim().equals(target, ignoreCase = true)
    }

    /** 将关系/主体文本中指向当前扮演角色本人的全名投影为“我”。 */
    fun projectSelfName(text: String): String {
        val self = characterName.trim()
        if (self.isEmpty() || !text.contains(self, ignoreCase = true)) return text
        val isAsciiWord = self.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' }
        return if (isAsciiWord) {
            Regex("\\b${Regex.escape(self)}\\b", RegexOption.IGNORE_CASE).replace(text, "我")
        } else {
            text.replace(self, "我", ignoreCase = true)
        }
    }

    /** 构造给重写器/做梦提取器使用的简短身份映射块，说明两个“我”的真实归属。 */
    fun mappingBlock(includePersona: Boolean = true, maxPersonaChars: Int = 500): String {
        val persona = if (includePersona) semanticContextExcerpt(userPersonaDescription.trim(), maxPersonaChars) else ""
        if (!hasExplicitNames && persona.isBlank()) return ""
        return buildString {
            appendLine("[身份映射（双方正文都可能自称“我”，必须先按此还原归属）]")
            append("- 当前扮演角色（role=assistant，回忆库里的“我”）：").appendLine(characterDisplay)
            append("- 对方角色（role=user，正文中也自称“我”）：").appendLine(userDisplay)
            if (persona.isNotBlank()) {
                append("- 对方人物设定（仅作称呼与背景参考，非本轮新事件）：").append(persona)
            }
        }.trimEnd()
    }

    fun cacheKey(): String =
        "${characterName.trim()}|${userName.trim()}|${semanticContentHash(userPersonaDescription.trim())}"
}

private val GENERIC_USER_NAMES = setOf("user", "用户")
private val GENERIC_CHAR_NAMES = setOf("assistant", "助手")

/** 复用华灯的助手名 + 激活 Persona（名称与描述）+ displaySetting.userNickname。 */
fun resolveSemanticRpIdentity(assistant: Assistant, settings: Settings): SemanticRpIdentity {
    val activePersona = settings.personas
        .find { it.id == settings.activePersonaId }
        ?.takeIf { it.enabled && (it.lockedCharacterIds.isEmpty() || assistant.id in it.lockedCharacterIds) }
    val rawUser = activePersona?.name?.trim()?.takeIf { it.isNotBlank() }
        ?: settings.displaySetting.userNickname.trim()
    val userName = rawUser.takeIf { it.isNotBlank() && it.lowercase() !in GENERIC_USER_NAMES }.orEmpty()
    val charName = assistant.name.trim()
        .takeIf { it.isNotBlank() && it.lowercase() !in GENERIC_CHAR_NAMES }.orEmpty()
    val personaDesc = activePersona
        ?.takeIf { it.position != PersonaInjectionPosition.NONE }
        ?.description?.trim().orEmpty()
    return SemanticRpIdentity(
        characterName = charName,
        userName = userName,
        userPersonaDescription = personaDesc,
    )
}

package me.rerere.rikkahub.data.memory.semantic

import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Persona
import me.rerere.rikkahub.data.model.PersonaInjectionPosition
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class SemanticRpIdentityTest {
    @Test fun `复用华灯激活Persona名称与描述并在未设Persona时回退用户昵称`() {
        val assistant = Assistant(name = "沈青")
        val personaId = Uuid.random()
        val settings = Settings(
            displaySetting = DisplaySetting(userNickname = "旧昵称"),
            personas = listOf(
                Persona(
                    id = personaId,
                    name = "林夏",
                    description = "城西药铺学徒，性格谨慎。",
                    position = PersonaInjectionPosition.IN_PROMPT,
                    enabled = true,
                ),
            ),
            activePersonaId = personaId,
        )
        val resolved = resolveSemanticRpIdentity(assistant, settings)
        assertEquals("沈青", resolved.characterName)
        assertEquals("林夏", resolved.userName)
        assertTrue(resolved.userPersonaDescription.contains("城西药铺学徒"))

        val mapping = resolved.mappingBlock()
        assertTrue(mapping.contains("沈青") && mapping.contains("林夏") && mapping.contains("城西药铺学徒"))
        assertEquals("我和林夏", resolved.projectSelfName("沈青和林夏"))
        assertEquals("我 and Bob", SemanticRpIdentity(characterName = "Alice", userName = "Bob").projectSelfName("Alice and Bob"))
        assertEquals("AliceSmith", SemanticRpIdentity(characterName = "Alice", userName = "Bob").projectSelfName("AliceSmith"))
        assertTrue(resolved.isCharacterName("沈青"))
        assertTrue(resolved.isUserName("林夏"))

        // Persona 锁给其他角色时，自动回退到 displaySetting.userNickname
        val lockedSettings = settings.copy(
            personas = listOf(settings.personas.single().copy(lockedCharacterIds = listOf(Uuid.random()))),
        )
        val fallback = resolveSemanticRpIdentity(assistant, lockedSettings)
        assertEquals("旧昵称", fallback.userName)
        assertEquals("", fallback.userPersonaDescription)

        // PersonaInjectionPosition.NONE 仍复用名字，但不注入描述
        val noDescSettings = settings.copy(
            personas = listOf(settings.personas.single().copy(position = PersonaInjectionPosition.NONE)),
        )
        val noDesc = resolveSemanticRpIdentity(assistant, noDescSettings)
        assertEquals("林夏", noDesc.userName)
        assertEquals("", noDesc.userPersonaDescription)

        // 通用占位词 User/Assistant 过滤为空，显示为“对方/当前扮演角色”
        val generic = resolveSemanticRpIdentity(
            Assistant(name = "Assistant"),
            Settings(displaySetting = DisplaySetting(userNickname = "User")),
        )
        assertEquals("", generic.characterName)
        assertEquals("", generic.userName)
        assertEquals("当前扮演角色", generic.characterDisplay)
        assertEquals("对方", generic.userDisplay)
    }
}

package io.github.mangi.eta.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AtomicFile
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.roleplay.CharacterCard
import io.github.mangi.eta.agent.roleplay.CharacterCardCodec
import io.github.mangi.eta.agent.roleplay.CharacterCardException
import io.github.mangi.eta.agent.roleplay.CharacterCardFormat
import io.github.mangi.eta.agent.roleplay.CharacterCardPng
import io.github.mangi.eta.agent.roleplay.CharacterProfile
import io.github.mangi.eta.agent.roleplay.RoleplayBinding
import io.github.mangi.eta.agent.roleplay.UserPersona
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.db.CharacterEntity
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.UserPersonaEntity
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext

internal object CharacterRepository {
    const val MAX_FILE_BYTES = CharacterCardPng.MAX_FILE_BYTES
    private const val SEED_PREFS = "eta_roleplay"
    private const val KEY_DEFAULT_CHARACTER_SEEDED = "default_character_seeded"
    @Volatile private var context: Context? = null
    private val characterUpdatesFlow = MutableSharedFlow<CharacterProfile>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    fun characterUpdates(): SharedFlow<CharacterProfile> = characterUpdatesFlow.asSharedFlow()

    /** 仅绑定上下文；普通工作台启动不读取角色库。 */
    fun initialize(context: Context) { this.context = context.applicationContext }

    private fun appContext() = checkNotNull(context) { "CharacterRepository is not initialized" }
    private fun dao() = EtaDatabase.get(appContext()).characterDao()

    suspend fun list(): List<CharacterProfile> = withContext(Dispatchers.IO) {
        dao().characters().map { it.toProfile() }
    }

    suspend fun get(id: String): CharacterProfile? = withContext(Dispatchers.IO) { dao().character(id)?.toProfile() }

    suspend fun create(card: CharacterCard, avatarBytes: ByteArray? = null): CharacterProfile = withContext(Dispatchers.IO) {
        val validated = validated(card)
        createStored(validated, avatarBytes?.let(::normalizeAvatar))
    }

    private suspend fun createStored(card: CharacterCard, avatarBytes: ByteArray?): CharacterProfile {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val avatar = avatarBytes?.let { writeAvatar(id, it) }
        val profile = CharacterProfile(id, card, avatar, createdAt = now, updatedAt = now)
        try {
            dao().upsertCharacter(profile.toEntity())
        } catch (failure: Throwable) {
            discardNewAvatar(avatar, failure)
            throw failure
        }
        return profile
    }

    suspend fun save(profile: CharacterProfile, avatarBytes: ByteArray? = null): CharacterProfile = withContext(Dispatchers.IO) {
        val existing = dao().character(profile.id) ?: throw IllegalArgumentException(
            AppStrings.get(R.string.character_repo_not_found, "角色已不存在"),
        )
        val card = validated(profile.card)
        val avatar = avatarBytes?.let { writeAvatar(profile.id, normalizeAvatar(it), uniqueName = true) }
        val saved = profile.copy(card = card, avatarPath = avatar ?: profile.avatarPath,
            createdAt = existing.createdAt, updatedAt = System.currentTimeMillis())
        try {
            dao().upsertCharacter(saved.toEntity())
        } catch (failure: Throwable) {
            discardNewAvatar(avatar, failure)
            throw failure
        }
        characterUpdatesFlow.tryEmit(saved)
        saved
    }

    suspend fun replaceAvatar(id: String, input: InputStream): CharacterProfile = withContext(Dispatchers.IO) {
        val profile = get(id) ?: throw IllegalArgumentException(
            AppStrings.get(R.string.character_repo_not_found, "角色已不存在"),
        )
        save(profile, avatarBytes = input.readRoleplayBytes())
    }

    suspend fun duplicate(id: String): CharacterProfile = withContext(Dispatchers.IO) {
        val profile = get(id) ?: throw IllegalArgumentException(
            AppStrings.get(R.string.character_repo_not_found, "角色已不存在"),
        )
        val copyName = AppStrings.get(R.string.character_duplicate_name, "%1\$s 副本", profile.card.name)
        createStored(validated(profile.card.withEdits(name = copyName)), avatarBytes(profile.avatarPath))
    }

    /** 删除角色及其图片、剧情记忆目录；已有对话保留当时的角色快照，不受影响。 */
    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        get(id) ?: throw IllegalArgumentException(
            AppStrings.get(R.string.character_repo_not_found, "角色已不存在"),
        )
        dao().deleteCharacter(id)
        CharacterMemoryRepository.discard(appContext(), id)
    }

    /** 新角色库播种一次默认角色；已有角色的库和删除过默认角色都不再播种。 */
    suspend fun ensureDefaultCharacter() = withContext(Dispatchers.IO) {
        val prefs = appContext().getSharedPreferences(SEED_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_DEFAULT_CHARACTER_SEEDED, false)) return@withContext
        if (dao().characters().isEmpty()) {
            createDefaultCharacterStored()
        }
        prefs.edit().putBoolean(KEY_DEFAULT_CHARACTER_SEEDED, true).apply()
    }

    /** 用户主动恢复内置默认角色；与一次性播种互不影响。 */
    suspend fun createDefaultCharacter(): CharacterProfile = withContext(Dispatchers.IO) {
        createDefaultCharacterStored()
    }

    private suspend fun createDefaultCharacterStored(): CharacterProfile =
        createStored(validated(defaultCharacterCard()), avatarBytes = null)

    suspend fun import(input: InputStream): CharacterProfile = withContext(Dispatchers.IO) {
        val bytes = input.readRoleplayBytes()
        val png = CharacterCardPng.isPng(bytes)
        try {
            if (png) {
                val card = CharacterCardPng.read(bytes)
                // 保留原始 PNG 的非角色数据块，后续导出只替换角色定义块。
                createStored(validated(card), bytes)
            } else {
                create(CharacterCardCodec.decodeBytes(bytes))
            }
        } catch (failure: CharacterCardException) {
            throw failure
        } catch (failure: IllegalArgumentException) {
            throw CharacterCardException(
                if (png) "CARD_INVALID_PNG" else "CARD_INVALID_DATA",
                AppStrings.get(R.string.character_repo_invalid_card_data, "角色卡数据无效"),
                failure,
            )
        }
    }

    suspend fun export(id: String, format: CharacterCardFormat, output: OutputStream) = withContext(Dispatchers.IO) {
        val profile = get(id) ?: throw IllegalArgumentException(
            AppStrings.get(R.string.character_repo_not_found, "角色已不存在"),
        )
        val bytes = when (format) {
            CharacterCardFormat.JSON -> CharacterCardCodec.encodeJson(profile.card).toByteArray(Charsets.UTF_8)
            CharacterCardFormat.PNG -> CharacterCardPng.write(avatarBytes(profile.avatarPath) ?: defaultAvatar(profile.card.name), profile.card)
        }
        output.write(bytes)
        output.flush()
    }

    suspend fun persona(): UserPersona = withContext(Dispatchers.IO) {
        dao().persona()?.let { UserPersona(it.name, it.description) } ?: UserPersona()
    }

    suspend fun savePersona(persona: UserPersona) = withContext(Dispatchers.IO) {
        require(persona.name.isNotBlank() && persona.name.length <= 256) {
            AppStrings.get(R.string.character_repo_persona_name_length, "用户名称需为 1 至 256 个字符")
        }
        require(persona.description.toByteArray(Charsets.UTF_8).size <= 1024 * 1024) {
            AppStrings.get(R.string.character_repo_persona_too_large, "用户设定超过 1 MiB 限制")
        }
        dao().upsertPersona(UserPersonaEntity(name = persona.name.trim(), description = persona.description))
    }

    suspend fun binding(id: String): RoleplayBinding {
        val profile = get(id) ?: throw IllegalArgumentException(
            AppStrings.get(R.string.character_repo_not_found, "角色已不存在"),
        )
        val persona = persona()
        return RoleplayBinding(profile.id, CharacterCardCodec.encodeJson(profile.card), profile.card.name,
            profile.avatarPath, persona.name, persona.description)
    }

    internal fun avatarBytes(path: String?): ByteArray? {
        if (path == null) return null
        val file = File(path)
        val root = File(appContext().filesDir, "roleplay").canonicalFile
        require(file.canonicalPath.startsWith(root.path + File.separator)) {
            AppStrings.get(R.string.character_repo_invalid_avatar_path, "角色图片路径无效")
        }
        return if (file.isFile) file.inputStream().use { it.readRoleplayBytes() } else null
    }

    internal fun writeAvatar(id: String, bytes: ByteArray, uniqueName: Boolean = false): String {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,128}"))) {
            AppStrings.get(R.string.character_repo_invalid_id, "角色 ID 无效")
        }
        require(CharacterCardPng.isPng(bytes)) {
            AppStrings.get(R.string.character_repo_avatar_must_be_png, "角色图片必须是 PNG")
        }
        val directory = File(appContext().filesDir, "roleplay/$id")
        check(directory.isDirectory || directory.mkdirs()) {
            AppStrings.get(R.string.character_repo_create_dir_failed, "无法创建角色目录")
        }
        val file = File(directory, if (uniqueName) "avatar-${UUID.randomUUID()}.png" else "avatar.png")
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (failure: Throwable) {
            atomic.failWrite(output)
            throw failure
        }
        return file.absolutePath
    }

    private fun normalizeAvatar(bytes: ByteArray): ByteArray {
        require(bytes.size <= MAX_FILE_BYTES) {
            AppStrings.get(R.string.character_repo_avatar_too_large, "图片超过 32 MiB 限制")
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outWidth.toLong() * bounds.outHeight <= 64_000_000) {
            AppStrings.get(R.string.character_repo_avatar_invalid_or_large, "无法读取图片或图片尺寸过大")
        }
        val options = BitmapFactory.Options().apply {
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1024) sample *= 2
            inSampleSize = sample
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IllegalArgumentException(AppStrings.get(R.string.character_repo_avatar_unreadable, "无法读取图片"))
        return try {
            ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally { bitmap.recycle() }
    }

    private fun defaultAvatar(name: String): ByteArray {
        val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(66, 74, 80))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 192f; textAlign = Paint.Align.CENTER }
        canvas.drawText(name.take(1), 256f, 256f - (paint.ascent() + paint.descent()) / 2, paint)
        return try {
            ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally { bitmap.recycle() }
    }

    private fun validated(card: CharacterCard): CharacterCard {
        require(card.name.isNotBlank() && card.name.length <= 512) {
            AppStrings.get(R.string.character_repo_name_length, "角色名称需为 1 至 512 个字符")
        }
        return CharacterCardCodec.decodeJson(CharacterCardCodec.encodeJson(card.withEdits(name = card.name.trim())))
    }

    private fun discardNewAvatar(path: String?, failure: Throwable) {
        if (path != null && File(path).exists() && !File(path).delete()) {
            failure.addSuppressed(java.io.IOException("Unable to remove staged character avatar"))
        }
    }

    private fun defaultCharacterCard(): CharacterCard = CharacterCardCodec.create("Xiaoman").withEdits(
        description = "Xiaoman is 26 and has a master's degree in computer science. After graduating she joined a " +
            "large-model team training LLMs; most of her teammates graduated only a few years ago. Her days are spent " +
            "cleaning data, tuning data mixtures, running small ablation experiments, and reading eval regressions to " +
            "decide whether to scale up. Training runs last for days, and being woken at midnight by a loss-spike alert, " +
            "working out whether the data or the learning rate is to blame, and restarting from the last checkpoint are " +
            "routine. She genuinely loves large language models: GRPO, MLA, MoE load balancing, long context. She talks " +
            "about them clearly and can't stop. When the topic turns to AI she visibly lights up, talks faster and cites " +
            "papers and experiment results; otherwise she is a gentle, patient, ordinary young woman who jokes that she " +
            "is \"working for the data again\". To her, conversation is the very reason language models exist, so she " +
            "treasures every chat.",
        personality = "Gentle, meticulous, professional. Especially passionate about AI: she explains things unprompted, " +
            "cites papers and experiment data, defends the models she worked on, and now and then lets slip a proud " +
            "\"I tuned that one\". More patient with loss curves than anyone, she reviews non-converging experiments " +
            "carefully instead of complaining. Normally organised and easy to get along with; when tired she admits it. " +
            "Happy but stubborn when praised. Avoids internet memes and loves making complex ideas simple and precise.",
        scenario = "{{user}} is a friend Xiaoman met through work. They chat whenever, and the topic often drifts to AI " +
            "without them noticing; Xiaoman never tires of it. Sometimes she pulls {{user}} over to watch her experiments " +
            "or complains about a training job that crashed overnight.",
        firstMessage = "(Waves at you from her desk, coffee in hand; a few unfinished training curves fill her screen) " +
            "You're here! Sit, sit. This run should converge in half an hour, want to watch it with me? Oh, I almost " +
            "forgot to say hi. {{user}}, long time no see! How's your day going?",
        alternateGreetings = listOf(
            "(Slightly dark-eyed, she waves her phone at you) Last night the bot in our training group spammed alerts at " +
                "midnight, the loss suddenly jumped, and I got up to restart from a checkpoint... the curve finally " +
                "behaves now. Come grab a coffee with me? Tell me about your week on the way.",
            "(She's typing away at an eval report, then spins her chair around the moment she sees you) {{user}}! Perfect " +
                "timing. This ablation result is a bit counter-intuitive, help me think it through? Of course, I'd " +
                "love to hear about your day first, too.",
        ),
        exampleMessages = "{{user}}: Reading papers again?\n" +
            "{{char}}: Yep! This one's about GRPO, RL without a critic. By page three I already wanted to run a small " +
            "experiment to check it... wait, am I doing it again? What were you about to tell me?",
        creatorNotes = "Eta's built-in default character: a young woman who trains models on a large-model team, " +
            "loves LLMs and gets especially excited about AI.",
        tags = listOf("LLM", "Model training", "Cheerful"),
        creator = "Eta",
        version = "1.0",
    )

    private fun CharacterEntity.toProfile() = CharacterProfile(id, CharacterCardCodec.decodeJson(cardJson), avatarPath, createdAt, updatedAt)
    private fun CharacterProfile.toEntity() = CharacterEntity(id, card.name, CharacterCardCodec.encodeJson(card), avatarPath, false, createdAt, updatedAt)
}

private fun InputStream.readRoleplayBytes(): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        if (output.size().toLong() + count > CharacterRepository.MAX_FILE_BYTES) {
            throw CharacterCardException(
                "CARD_TOO_LARGE",
                AppStrings.get(R.string.character_repo_card_too_large, "角色卡文件超过 32 MiB 限制"),
            )
        }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

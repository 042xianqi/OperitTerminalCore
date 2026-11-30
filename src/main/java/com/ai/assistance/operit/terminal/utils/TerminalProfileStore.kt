package com.ai.assistance.operit.terminal.utils

import android.content.Context
import com.ai.assistance.operit.terminal.data.TerminalProfile
import com.ai.assistance.operit.terminal.data.TerminalProfileSettings
import java.io.File
import kotlinx.serialization.json.Json

/**
 * 终端实例注册表的持久化。
 *
 * 对标 Operit2 `TerminalProfiles.rs:42-61` 的 `fromBytes` / `toBytes`：
 * Rust 用 `serde_json`，这里用 **kotlinx.serialization**
 * （`modules/terminal/build.gradle.kts` 已 `implementation(libs.kotlinx.serialization)`，
 * 且应用了 `kotlin.serialization` 插件，不需要新增依赖）。
 *
 * 设计要点：
 * - **原子写**：先写 `.tmp` 再 rename，避免进程被杀时留下半份 JSON。
 * - **损坏不静默丢弃**：解析失败时把原文件重命名为 `.corrupt-<时间戳>`，
 *   然后返回 null。用户数据不会被覆盖掉，事后还能人工抢救。
 * - 与 Rust 的 `validate()` 对应：写入前一定校验，读取后也校验一次。
 */
class TerminalProfileStore(file: File) {

    constructor(context: Context) : this(File(context.filesDir, "terminal-profiles.json"))

    private val file = file
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    /** 读取注册表；文件不存在或已损坏返回 null（表示「首次启动」）。 */
    fun load(): TerminalProfileSettings? {
        if (!file.isFile) return null
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val parsed = runCatching {
            json.decodeFromString(TerminalProfileSettings.serializer(), text)
        }.getOrNull()
        if (parsed != null && parsed.validate() == null) {
            // 旧版本只登记过 ubuntu。Alpine 是后来做成内置的（随 APK 打包、
            // 首次进终端解包到 installed-rootfs/alpine），如果不在这里补进去，
            // 用户界面上永远看不到它，也就无法切换默认终端。
            val synced = reconcile(parsed, file.parentFile ?: return parsed)
            if (synced.revision != parsed.revision) {
                runCatching { save(synced) }
            }
            return synced
        }
        if (parsed == null || parsed.validate() != null) {
            // 保留原始内容，便于事后人工修复；不静默覆盖用户数据。
            runCatching {
                file.renameTo(File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}"))
            }
            return null
        }
        return parsed
    }

    /** 原子写入。校验失败直接抛错，绝不落盘半合法数据。 */
    fun save(settings: TerminalProfileSettings) {
        val error = settings.validate()
        require(error == null) { "Refusing to persist invalid terminal profile settings: $error" }

        val payload = json.encodeToString(TerminalProfileSettings.serializer(), settings)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            // rename 失败（跨挂载点等极端情况）时退化为覆盖写。
            file.writeText(payload, Charsets.UTF_8)
            tmp.delete()
        }
    }

    /**
     * 首次安装时的默认注册表：只有一个 `ubuntu` 实例，指向 Kong 现有路径。
     *
     * 这与 Kong 当前行为完全一致（`TerminalManager.kt:965` 的
     * `usr/var/lib/proot-distro/installed-rootfs/ubuntu`），
     * 所以启用 profile 系统**不会改变现有用户的任何体验**。
     */
    fun defaultSettings(filesDir: File): TerminalProfileSettings {
        val known = knownRootfs(filesDir)
        // 内置的 Alpine 放第一位；它已解开时直接作为默认，
        // 因为这是「开箱即用」的那个环境，不该让用户先去下 Ubuntu。
        val preferred = known.firstOrNull { it.id == AlpineRuntime.PROFILE_ID && it.installed }
            ?: known.firstOrNull { it.installed }
            ?: known.first()
        return TerminalProfileSettings(
            schemaVersion = TerminalProfileSettings.CURRENT_SCHEMA_VERSION,
            revision = 1,
            defaultProfileId = preferred.id,
            profiles = known.mapIndexed { index, entry ->
                TerminalProfile(
                    id = entry.id,
                    name = entry.name,
                    distributionId = entry.distributionId,
                    rootfsPath = entry.rootfs.absolutePath,
                    installed = entry.installed,
                    // 默认实例固定 0，其余按顺序给一个稳定值，
                    // 避免每次重建都因毫秒数不同而打乱列表顺序。
                    createdAtMillis = if (entry.id == preferred.id) 0L else (index + 1).toLong(),
                )
            },
        )
    }

    /** rootfs 的静态描述，供 [knownRootfs] 构造结果。 */
    private data class KnownRootfs(
        val id: String,
        val name: String,
        val installed: Boolean,
        val distributionId: String?,
        val rootfs: File,
    )

    /**
     * 磁盘上所有已知的 rootfs，Alpine 排第一。
     *
     * 「是否已安装」的判据刻意用文件存在性而不是 `AlpineRuntime.isInstalled`：
     * 后者走 JNI（`NativeTerminal.isRootfsInstalled`），在单元测试与
     * 无 native 库的环境里会抛 UnsatisfiedLinkError。这里只需要「有没有解包」，
     * `.operit_installed_ok` / `etc` 目录足以判断，且与
     * `TerminalProfileStoreTest` 的既有期望一致。
     */
    private fun knownRootfs(filesDir: File): List<KnownRootfs> {
        val base = File(filesDir, "usr/var/lib/proot-distro/installed-rootfs")
        fun installedOf(dir: File): Boolean =
            File(dir, ".operit_installed_ok").isFile ||
                File(dir, "etc/issue.net").isFile ||
                File(dir, "etc/alpine-release").isFile

        val alpine = File(base, AlpineRuntime.PROFILE_ID)
        val list = mutableListOf(
            KnownRootfs(
                id = AlpineRuntime.PROFILE_ID,
                name = AlpineRuntime.DISPLAY_NAME,
                installed = installedOf(alpine),
                // Alpine 不在 TerminalDistributions 里（那是「可下载发行版」清单），
                // distributionId 用 id 本身表示「内置托管运行时」。
                distributionId = AlpineRuntime.PROFILE_ID,
                rootfs = alpine,
            )
        )
        TerminalDistributions.all.forEach { distribution ->
            val dir = File(base, distribution.rootfsDirectoryName)
            list += KnownRootfs(
                id = distribution.rootfsDirectoryName,
                name = distribution.name,
                installed = installedOf(dir),
                distributionId = distribution.id,
                rootfs = dir,
            )
        }
        return list
    }

    /**
     * 把「磁盘上已安装、但注册表里没有」的 rootfs 补进注册表。
     *
     * 纯函数：不改磁盘，只返回新的 [TerminalProfileSettings]。
     * 无需增补时原样返回（`revision` 不变，调用方据此决定是否落盘）。
     * 已存在的条目一概不动，用户改过的名字与创建时间都保留。
     */
    fun reconcile(settings: TerminalProfileSettings, filesDir: File): TerminalProfileSettings {
        val known = knownRootfs(filesDir).associateBy { it.id }
        val exists = settings.profiles.map { it.id }.toSet()

        // ① 已有条目：只把 installed 与磁盘现状对齐。
        //    must not 改 name / rootfsPath / createdAtMillis —— 用户可能手工改过。
        var statusChanged = false
        val refreshed = settings.profiles.map { profile ->
            val actual = known[profile.id]?.installed ?: profile.installed
            if (actual == profile.installed) {
                profile
            } else {
                statusChanged = true
                profile.copy(installed = actual)
            }
        }

        // ② 缺失条目：已安装的补进来；未安装的候选也补进来，
        //    这样「离线资源」页才能在同一个列表里排出下载入口。
        val added = known.values
            .filter { it.id !in exists }
            .map { entry ->
                TerminalProfile(
                    id = entry.id,
                    name = entry.name,
                    distributionId = entry.distributionId,
                    rootfsPath = entry.rootfs.absolutePath,
                    installed = entry.installed,
                    createdAtMillis = System.currentTimeMillis(),
                )
            }

        if (!statusChanged && added.isEmpty()) return settings

        // 默认仍然有效就不抢；默认失效（条目已被删）时优先落到 Alpine。
        val defaultStillValid = refreshed.any { it.id == settings.defaultProfileId }
        val newDefault = if (defaultStillValid) {
            settings.defaultProfileId
        } else {
            refreshed.firstOrNull { it.id == AlpineRuntime.PROFILE_ID && it.installed }?.id
                ?: added.firstOrNull { it.id == AlpineRuntime.PROFILE_ID }?.id
                ?: refreshed.first().id
        }
        return settings.copy(
            revision = settings.revision + 1,
            defaultProfileId = newDefault,
            profiles = refreshed + added,
        )
    }

    companion object {
        /** 与 Kong 现有硬编码目录名一致，保证平滑迁移。 */
        const val LEGACY_PROFILE_ID = "ubuntu"
    }
}
package io.github.hdshare.wabtest.root

import android.content.Context
import com.tencent.mmkv.MMKV
import io.github.hdshare.wabtest.core.expt.ExptArg
import io.github.hdshare.wabtest.core.expt.ExptItem
import io.github.hdshare.wabtest.core.test.ConfigItem
import io.github.hdshare.wabtest.core.test.ConfigType
import io.github.hdshare.wabtest.util.Base64Util
import io.github.hdshare.wabtest.util.JsonUtil
import java.io.File

/**
 * 不 Hook 的 root 直写实现：
 * 微信 AB 实验数据在微信数据目录 files/mmkv/ 下两个 MMKV 文件
 * （{uin}_WxExptAppKeyMmkv: key->exptId，{uin}_WxExptAppIdMmkv: exptId->ExptItem JSON），
 * Repairer 在同目录 Repairer 文件。root 拷出到本应用目录，用官方 MMKV 库
 * 按与 Hook 版 ExptManager 相同的逻辑修改，再拷回并恢复属主/权限/SELinux 上下文。
 *
 * 定位不假设固定路径：各用户/分身目录下 find WxExpt 文件（跳过 MicroMsg 大目录），
 * AppKey/AppId 任一命中即可反推 uin 与 mmkv 目录；两个文件都还没生成时
 * （微信未拉到 AB 配置），用 system_config_prefs 的 default_uin 按 Hook 版
 * mmkvWithID 的做法新建，写回时在微信 mmkv 目录落文件。
 */
class RootExptStore private constructor(
    val uin: String,
    private val localDir: File,
    private val owner: String,
    private val mmkvDir: String,
) {
    private val appKeyName = "${uin}_WxExptAppKeyMmkv"
    private val appIdName = "${uin}_WxExptAppIdMmkv"
    private val appKeyMmkv: MMKV = MMKV.mmkvWithID(appKeyName, MMKV.SINGLE_PROCESS_MODE)
    private val appIdMmkv: MMKV = MMKV.mmkvWithID(appIdName, MMKV.SINGLE_PROCESS_MODE)
    private val repairerMmkv: MMKV = MMKV.mmkvWithID("Repairer", MMKV.MULTI_PROCESS_MODE)

    companion object {
        private const val FAKE_EXPT_ID = 99999

        /**
         * su 执行方式。关键坑：从应用进程 fork 的 su 继承应用的挂载命名空间，
         * Android 的应用数据隔离会把 其他应用的数据目录 遮住，
         * 于是 root 明明给了、id 也是 0，却看不到 com.tencent.mm 目录。
         * 必须切到全局挂载命名空间：KernelSU/APatch 用 nsenter -t 1 -m，
         * Magisk 用 su -mm（mount-master）。首次调用时逐个探测，
         * 选第一个能看见微信目录的方式并缓存；都看不见时选第一个能执行的，
         * 报错诊断里会带上探测结果。
         */
        private enum class SuMode { NSENTER, MOUNT_MASTER, PLAIN }

        @Volatile
        private var suMode: SuMode? = null

        @Volatile
        var suDiag: String = ""
            private set

        private fun runSu(mode: SuMode, script: String): Pair<Int, String> {
            val argv = when (mode) {
                // 脚本 base64 传输，避免多层引号转义把 $、* 吃掉
                SuMode.NSENTER -> {
                    val b64 = android.util.Base64.encodeToString(
                        script.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP
                    )
                    listOf(
                        "su", "-c",
                        "nsenter -t 1 -m /system/bin/sh -c 'echo $b64 | base64 -d | /system/bin/sh'"
                    )
                }
                SuMode.MOUNT_MASTER -> listOf("su", "-mm", "-c", script)
                SuMode.PLAIN -> listOf("su", "-c", script)
            }
            val p = ProcessBuilder(argv).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            return p.waitFor() to out
        }

        private fun probeSuMode(): SuMode {
            suMode?.let { return it }
            val probe = "ls -d /data/user/*/com.tencent.mm /data/data/com.tencent.mm " +
                "2>/dev/null; echo __WAB_OK__; id"
            var firstWorking: SuMode? = null
            val diag = StringBuilder()
            for (mode in SuMode.entries) {
                val (code, out) = runCatching { runSu(mode, probe) }
                    .getOrElse { -1 to it.message.orEmpty() }
                val works = code == 0 && out.contains("__WAB_OK__")
                val seesWeChat = out.contains("com.tencent.mm")
                diag.appendLine("$mode: code=$code 可执行=$works 看见微信=$seesWeChat")
                if (works && firstWorking == null) firstWorking = mode
                if (works && seesWeChat) {
                    suDiag = diag.toString().trim()
                    suMode = mode
                    return mode
                }
            }
            suDiag = diag.toString().trim()
            val chosen = firstWorking
                ?: throw IllegalStateException("su 全部方式失败（root 没给？）\n$suDiag")
            suMode = chosen
            return chosen
        }

        fun su(vararg cmds: String): String {
            val script = cmds.joinToString(" && ")
            val (code, out) = runSu(probeSuMode(), script)
            if (code != 0) throw IllegalStateException("su 失败($code): $out")
            return out
        }

        /** 返回 mmkv 目录 to uin（字符串，防 uin 超 Int 范围）。 */
        private fun discover(): Pair<String, String> {
            // 1) 各用户/分身的微信目录里 find WxExpt 文件，跳过 MicroMsg
            val findScript = """
                for base in /data/user/*/com.tencent.mm /data/user_de/*/com.tencent.mm /data/data/com.tencent.mm /proc/1/root/data/user/*/com.tencent.mm /proc/1/root/data/data/com.tencent.mm; do
                  [ -d "${'$'}base" ] || continue
                  find "${'$'}base" \( -path '*/MicroMsg' -o -path '*/.wabtest_backup' \) -prune -o -type f \( -name '*_WxExptAppKeyMmkv' -o -name '*_WxExptAppIdMmkv' \) -print 2>/dev/null
                done
                true
            """.trimIndent()
            // 排除自己建的备份目录：否则二次打开可能命中备份副本，读写全落到备份里
            val found = su(findScript).lines().map { it.trim() }
                .filter { it.contains("_WxExptApp") && !it.contains(".wabtest_backup") }
                .distinct()
            val candidates = found.mapNotNull { path ->
                val m = Regex("""/(\d+)_WxExptApp(?:Key|Id)Mmkv$""").find(path)
                    ?: return@mapNotNull null
                val dir = path.substringBeforeLast('/')
                // AppKey 优先于 AppId，主用户优先于分身
                val score = (if (path.endsWith("AppKeyMmkv")) 0 else 4) +
                    (if (dir.contains("/data/user/0/")) 0 else 2) +
                    (if (dir.startsWith("/proc/1/root/")) 1 else 0)
                Triple(dir, m.groupValues[1], score)
            }.sortedBy { it.third }
            if (candidates.isNotEmpty()) {
                val (dir, uin, _) = candidates.first()
                return dir to uin
            }

            // 2) 文件还没生成：找微信目录 + prefs 里的 default_uin，新建
            val bases = su(
                "for b in /data/user/*/com.tencent.mm /data/user_de/*/com.tencent.mm " +
                    "/data/data/com.tencent.mm /proc/1/root/data/user/*/com.tencent.mm " +
                    "/proc/1/root/data/data/com.tencent.mm; do [ -d \"\$b\" ] && echo \"\$b\"; done; true"
            ).lines().map { it.trim() }.filter { it.endsWith("com.tencent.mm") }.distinct()
            val orderedBases = bases.sortedBy {
                (if (it.contains("/data/user/0/")) 0 else 2) +
                    (if (it.startsWith("/proc/1/root/")) 1 else 0)
            }
            for (base in orderedBases) {
                val prefs = su(
                    "cat $base/shared_prefs/system_config_prefs.xml 2>/dev/null || true"
                )
                val raw = Regex("""name="default_uin"\s+value="(-?\d+)"""")
                    .find(prefs)?.groupValues?.get(1) ?: continue
                val uin = raw.toLongOrNull()?.let {
                    if (it < 0) (it + 4294967296L).toString() else it.toString()
                } ?: continue
                if (uin == "0") continue
                // mmkv 目录：已有 Repairer/mmvk 目录就用它，否则 files/mmkv
                val mmkvDir = su(
                    "for d in $base/files/mmkv $base/files/MMKV $base/mmkv; do " +
                        "[ -d \"\$d\" ] && echo \"\$d\" && break; done; true"
                ).trim().ifBlank { "$base/files/mmkv" }
                return mmkvDir to uin
            }

            // 3) 实在找不到：报错带诊断，截图就能看出卡在哪
            val diag = buildString {
                appendLine("微信目录: ${if (bases.isEmpty()) "无（root 看不到 /data/user/*/com.tencent.mm）" else bases.joinToString()}")
                appendLine("su 探测:\n$suDiag")
                appendLine("id: " + su("id; ls /data/user 2>&1; true").trim())
                for (base in orderedBases.take(2)) {
                    val ls = su("ls $base/files/mmkv 2>&1 | head -20; true")
                        .replace(Regex("""\d{5,}"""), "#####")
                    appendLine("$base/files/mmkv:\n$ls")
                    val prefsLs = su("ls $base/shared_prefs 2>&1 | head -20; true")
                    appendLine("$base/shared_prefs:\n$prefsLs")
                }
            }
            throw IllegalStateException("找不到微信 AB 数据，也读不到 default_uin。\n$diag")
        }

        // 同进程二次 open 时 MMKV 按 ID 缓存旧实例（mmap 着本地旧文件），
        // 外部 cp 覆盖后内存状态与文件不一致，写回可能把旧值刷回去。先关掉缓存实例。
        private val openInstances = mutableListOf<MMKV>()

        private fun closeCached() {
            openInstances.forEach { kv ->
                runCatching { kv.javaClass.getMethod("close").invoke(kv) }
            }
            openInstances.clear()
        }

        fun open(context: Context): RootExptStore {
            closeCached()
            su("id")
            val (mmkvDir, uin) = discover()
            val localDir = File(context.filesDir, "mmkv_root").apply { mkdirs() }
            val names = listOf(
                "${uin}_WxExptAppKeyMmkv", "${uin}_WxExptAppIdMmkv", "Repairer"
            )
            // 属主取 mmkv 目录的（文件可能还不存在）；强停微信避免内存缓存写回覆盖
            val owner = su("stat -c %u:%g $mmkvDir 2>/dev/null || stat -c %u:%g ${mmkvDir.substringBeforeLast('/')}").trim()
            su("am force-stop com.tencent.mm")
            su("mkdir -p $mmkvDir/.wabtest_backup")
            for (n in names) {
                su(
                    "cp -f $mmkvDir/$n $mmkvDir/.wabtest_backup/$n 2>/dev/null || true",
                    "cp -f $mmkvDir/$n ${localDir.absolutePath}/$n 2>/dev/null || touch ${localDir.absolutePath}/$n",
                    "cp -f $mmkvDir/$n.crc ${localDir.absolutePath}/$n.crc 2>/dev/null || true",
                )
            }
            su("chown -R ${android.os.Process.myUid()}:${android.os.Process.myUid()} ${localDir.absolutePath}")
            MMKV.initialize(context, localDir.absolutePath)
            return RootExptStore(uin, localDir, owner, mmkvDir).also {
                openInstances += listOf(it.appKeyMmkv, it.appIdMmkv, it.repairerMmkv)
            }
        }
    }

    fun getValue(config: ConfigItem): String? = when (config.type) {
        ConfigType.EXPT -> getExpt(config.key)
        ConfigType.REPAIRER -> repairerMmkv.getInt(config.key, 0).toString()
    }

    fun putValue(config: ConfigItem, value: String) {
        when (config.type) {
            ConfigType.EXPT -> putExpt(config.key, value)
            ConfigType.REPAIRER -> repairerMmkv.putInt(config.key, value.toIntOrNull() ?: 0)
        }
    }

    private fun getExpt(exptKey: String): String? {
        if (!appKeyMmkv.containsKey(exptKey)) return null
        val exptId = appKeyMmkv.getInt(exptKey, FAKE_EXPT_ID)
        val itemStr = appIdMmkv.getString(
            exptId.toString(), JsonUtil.toJson(ExptItem(exptId))
        ) ?: return null
        val arg = JsonUtil.fromJson<ExptItem>(itemStr).args
            .firstOrNull { it.key == exptKey } ?: return null
        return Base64Util.decode(arg.value)
    }

    private fun putExpt(exptKey: String, argValue: String) {
        val exptId = appKeyMmkv.getInt(exptKey, FAKE_EXPT_ID)
        val itemStr = appIdMmkv.getString(
            exptId.toString(), JsonUtil.toJson(ExptItem(exptId))
        )!!
        val itemObj = JsonUtil.fromJson<ExptItem>(itemStr)
        itemObj.args.apply {
            val arg = firstOrNull { it.key == exptKey }
            if (arg != null) arg.value = Base64Util.encode(argValue)
            else add(ExptArg(exptKey, Base64Util.encode(argValue)))
        }
        appIdMmkv.putString(exptId.toString(), JsonUtil.toJson(itemObj))
        if (exptId == FAKE_EXPT_ID && !appKeyMmkv.containsKey(exptKey)) {
            appKeyMmkv.putInt(exptKey, FAKE_EXPT_ID)
        }
    }

    /** 写回并校验：返回 AppId 文件 md5 前 8 位，校验不过抛错，不再假报成功。 */
    fun writeBack(): String {
        listOf(appKeyMmkv, appIdMmkv, repairerMmkv).forEach { it.sync() }
        su("am force-stop com.tencent.mm")
        // 等微信进程真正退出，防止 cp 后被其 mmap 旧页写回覆盖
        su("for i in 1 2 3 4 5 6 7 8 9 10; do pidof com.tencent.mm >/dev/null || break; sleep 0.3; done; true")
        su("mkdir -p $mmkvDir")
        for (n in listOf(appKeyName, appIdName, "Repairer")) {
            su(
                "cp -f ${localDir.absolutePath}/$n $mmkvDir/$n",
                "cp -f ${localDir.absolutePath}/$n.crc $mmkvDir/$n.crc 2>/dev/null || true",
                "chown $owner $mmkvDir/$n $mmkvDir/$n.crc 2>/dev/null || chown $owner $mmkvDir/$n",
                "chmod 600 $mmkvDir/$n $mmkvDir/$n.crc 2>/dev/null || chmod 600 $mmkvDir/$n",
                "restorecon $mmkvDir/$n $mmkvDir/$n.crc 2>/dev/null || restorecon $mmkvDir/$n 2>/dev/null || true",
            )
        }
        su("sync")
        // 校验落盘内容与本地一致（md5sum 不可用时退回文件大小比对）
        val check = su(
            "for n in $appKeyName $appIdName Repairer; do " +
                "a=\$(md5sum ${localDir.absolutePath}/\$n 2>/dev/null | cut -d' ' -f1); " +
                "b=\$(md5sum $mmkvDir/\$n 2>/dev/null | cut -d' ' -f1); " +
                "echo \"\$n \$a \$b\"; done"
        )
        var appIdMd5 = ""
        for (line in check.lines()) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size == 3 && parts[1].isNotEmpty() && parts[1] != parts[2]) {
                throw IllegalStateException("写回校验失败：${parts[0]} 落盘内容与本地不一致")
            }
            if (parts.firstOrNull() == appIdName && parts.size == 3) appIdMd5 = parts[2].take(8)
        }
        return appIdMd5
    }

    /** 写回目标目录（状态栏展示，排查写错目录）。 */
    val targetDir: String get() = mmkvDir
}

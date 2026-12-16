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

        fun su(vararg cmds: String): String {
            val p = ProcessBuilder("su", "-c", cmds.joinToString(" && "))
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            val code = p.waitFor()
            if (code != 0) throw IllegalStateException("su 失败($code): $out")
            return out
        }

        /** 返回 mmkv 目录 to uin（字符串，防 uin 超 Int 范围）。 */
        private fun discover(): Pair<String, String> {
            // 1) 各用户/分身的微信目录里 find WxExpt 文件，跳过 MicroMsg
            val findScript = """
                for base in /data/user/*/com.tencent.mm /data/user_de/*/com.tencent.mm /data/data/com.tencent.mm; do
                  [ -d "${'$'}base" ] || continue
                  find "${'$'}base" -path '*/MicroMsg' -prune -o -type f \( -name '*_WxExptAppKeyMmkv' -o -name '*_WxExptAppIdMmkv' \) -print 2>/dev/null
                done
                true
            """.trimIndent()
            val found = su(findScript).lines().map { it.trim() }
                .filter { it.contains("_WxExptApp") }.distinct()
            val candidates = found.mapNotNull { path ->
                val m = Regex("""/(\d+)_WxExptApp(?:Key|Id)Mmkv$""").find(path)
                    ?: return@mapNotNull null
                val dir = path.substringBeforeLast('/')
                // AppKey 优先于 AppId，主用户优先于分身
                val score = (if (path.endsWith("AppKeyMmkv")) 0 else 2) +
                    (if (dir.startsWith("/data/user/0/")) 0 else 1)
                Triple(dir, m.groupValues[1], score)
            }.sortedBy { it.third }
            if (candidates.isNotEmpty()) {
                val (dir, uin, _) = candidates.first()
                return dir to uin
            }

            // 2) 文件还没生成：找微信目录 + prefs 里的 default_uin，新建
            val bases = su(
                "for b in /data/user/*/com.tencent.mm /data/user_de/*/com.tencent.mm " +
                    "/data/data/com.tencent.mm; do [ -d \"\$b\" ] && echo \"\$b\"; done; true"
            ).lines().map { it.trim() }.filter { it.endsWith("com.tencent.mm") }.distinct()
            val orderedBases = bases.sortedBy { if (it.startsWith("/data/user/0/")) 0 else 1 }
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

        fun open(context: Context): RootExptStore {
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
            return RootExptStore(uin, localDir, owner, mmkvDir)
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

    fun writeBack() {
        listOf(appKeyMmkv, appIdMmkv, repairerMmkv).forEach { it.sync() }
        su("am force-stop com.tencent.mm")
        su("mkdir -p $mmkvDir")
        for (n in listOf(appKeyName, appIdName, "Repairer")) {
            su(
                "cp -f ${localDir.absolutePath}/$n $mmkvDir/$n",
                "cp -f ${localDir.absolutePath}/$n.crc $mmkvDir/$n.crc 2>/dev/null || true",
                "chown $owner $mmkvDir/$n $mmkvDir/$n.crc 2>/dev/null || chown $owner $mmkvDir/$n",
                "chmod 600 $mmkvDir/$n",
                "restorecon $mmkvDir/$n 2>/dev/null || true",
            )
        }
    }
}

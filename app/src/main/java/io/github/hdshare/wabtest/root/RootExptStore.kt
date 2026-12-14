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
 * 微信 AB 实验数据在 /data/data/com.tencent.mm/files/mmkv/ 下两个 MMKV 文件
 * （{uin}_WxExptAppKeyMmkv: key->exptId，{uin}_WxExptAppIdMmkv: exptId->ExptItem JSON），
 * Repairer 在同目录 Repairer 文件。root 拷出到本应用目录，用官方 MMKV 库
 * 按与 Hook 版 ExptManager 相同的逻辑修改，再拷回并恢复属主/权限/SELinux 上下文。
 */
class RootExptStore private constructor(
    val uin: Int,
    private val localDir: File,
    private val owner: String,
) {
    private val appKeyName = "${uin}_WxExptAppKeyMmkv"
    private val appIdName = "${uin}_WxExptAppIdMmkv"
    private val appKeyMmkv: MMKV = MMKV.mmkvWithID(appKeyName, MMKV.SINGLE_PROCESS_MODE)
    private val appIdMmkv: MMKV = MMKV.mmkvWithID(appIdName, MMKV.SINGLE_PROCESS_MODE)
    private val repairerMmkv: MMKV = MMKV.mmkvWithID("Repairer", MMKV.MULTI_PROCESS_MODE)

    companion object {
        private const val WX_DATA = "/data/data/com.tencent.mm"
        private const val FAKE_EXPT_ID = 99999

        fun su(vararg cmds: String): String {
            val p = ProcessBuilder("su", "-c", cmds.joinToString(" && "))
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            val code = p.waitFor()
            if (code != 0) throw IllegalStateException("su 失败($code): $out")
            return out
        }

        fun open(context: Context): RootExptStore {
            su("id")
            val prefs = su("cat $WX_DATA/shared_prefs/system_config_prefs.xml")
            val uin = Regex("""name="default_uin"\s+value="(\d+)"""")
                .find(prefs)?.groupValues?.get(1)?.toInt()
                ?: throw IllegalStateException("读不到 default_uin，微信登录过吗")
            val localDir = File(context.filesDir, "mmkv_root").apply { mkdirs() }
            val names = listOf(
                "${uin}_WxExptAppKeyMmkv", "${uin}_WxExptAppIdMmkv", "Repairer"
            )
            val owner = su("stat -c %u:%g $WX_DATA/files/mmkv/${names[0]}").trim()
            // 强停微信，避免其内存缓存写回覆盖；备份原文件
            su("am force-stop com.tencent.mm")
            val backup = "$WX_DATA/files/mmkv/.wabtest_backup"
            su("mkdir -p $backup")
            for (n in names) {
                su(
                    "cp -f $WX_DATA/files/mmkv/$n $backup/$n 2>/dev/null || true",
                    "cp -f $WX_DATA/files/mmkv/$n ${localDir.absolutePath}/$n",
                    "cp -f $WX_DATA/files/mmkv/$n.crc ${localDir.absolutePath}/$n.crc 2>/dev/null || true",
                )
            }
            su("chown -R ${android.os.Process.myUid()}:${android.os.Process.myUid()} ${localDir.absolutePath}")
            MMKV.initialize(context, localDir.absolutePath)
            return RootExptStore(uin, localDir, owner)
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
        for (n in listOf(appKeyName, appIdName, "Repairer")) {
            su(
                "cp -f ${localDir.absolutePath}/$n $WX_DATA/files/mmkv/$n",
                "cp -f ${localDir.absolutePath}/$n.crc $WX_DATA/files/mmkv/$n.crc 2>/dev/null || true",
                "chown $owner $WX_DATA/files/mmkv/$n $WX_DATA/files/mmkv/$n.crc 2>/dev/null || chown $owner $WX_DATA/files/mmkv/$n",
                "chmod 600 $WX_DATA/files/mmkv/$n",
                "restorecon $WX_DATA/files/mmkv/$n 2>/dev/null || true",
            )
        }
    }
}

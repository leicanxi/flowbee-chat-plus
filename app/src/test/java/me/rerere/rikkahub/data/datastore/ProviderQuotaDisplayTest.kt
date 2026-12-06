package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.QuotaQuery
import me.rerere.ai.provider.supportsQuota
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderQuotaDisplayTest {
    private val flowBee = DEFAULT_PROVIDERS.single { it.isBuiltInFlowBee } as ProviderSetting.OpenAI

    // 内置 FlowBee 的余额由站点接口给出（FlowBeeClient），没有通用的 quotaQuery：
    // 填了密钥才显示，没填时三个显示位置都留空
    @Test
    fun `builtin flowbee shows the balance only after a key is saved`() {
        assertFalse(flowBee.supportsQuota)
        assertFalse(flowBee.showsQuota)
        assertTrue(flowBee.copy(apiKey = "sk-1").showsQuota)
    }

    // 其它提供商照旧：额度查询开关打开才显示
    @Test
    fun `other providers follow the quota query switch`() {
        val plain = ProviderSetting.OpenAI(name = "Other", baseUrl = "https://example.com/v1")
        assertFalse(plain.showsQuota)
        assertTrue(plain.copy(quotaQuery = QuotaQuery(enabled = true)).showsQuota)
    }
}

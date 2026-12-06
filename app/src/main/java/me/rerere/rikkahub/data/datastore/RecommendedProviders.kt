package me.rerere.rikkahub.data.datastore

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import me.rerere.ai.provider.ProviderSetting

/**
 * 推荐的提供商列表，在提供商设置页右上角的推荐 Sheet 中展示。
 *
 * 只放官方 FlowBee 一条，用的是**和内置那条相同的固定 Uuid**（见
 * `SettingProviderPage` 里「推荐提供商保留固定 id」那段注释，读盘后要按 id 补回
 * 不落盘的描述）。所以内置 FlowBee 在的时候，这一条会显示为「已添加」，点「+」也不会
 * 造出第二份 —— 密钥依旧只在设置页那张卡片上填一次。
 */
val RECOMMENDED_PROVIDERS: List<ProviderSetting> = listOf(
    ProviderSetting.OpenAI(
        id = FLOWBEE_PROVIDER_ID,
        name = "FlowBee",
        baseUrl = "https://flowbee.top/v1",
        apiKey = "",
        enabled = true,
        // 余额与内置那条同理，由 FlowBeeClient 读站点接口给出，不走通用的 quotaQuery
        // （这里曾经写死 `data.total_available / 500000`，是令牌口径，且相对地址会请求到
        // `/v1/api/usage/token/` —— 404）
        description = {
            Text(
                text = buildAnnotatedString {
                    append("官方聚合站，一把密钥即可调用 DeepSeek、Qwen、GLM、Claude、GPT 等主流模型，免费额度优先。")
                    appendLine()
                    append("注册后在站点创建令牌，把密钥填进来即可使用：")
                    withLink(LinkAnnotation.Url("https://flowbee.top/")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("https://flowbee.top")
                        }
                    }
                }
            )
        },
        shortDescription = {
            Text("官方直连，填入密钥即可使用")
        },
    ),
)

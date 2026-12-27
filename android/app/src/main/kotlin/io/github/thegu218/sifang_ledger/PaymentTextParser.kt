package io.github.thegu218.sifang_ledger

import java.util.Locale
import kotlin.math.roundToLong

data class NativeParsedPayment(
    val platformCode: String, // "wechat" | "alipay" | "unknown"
    val platformLabel: String,
    val preferredAccountName: String,
    val typeCode: String, // "expense" | "income"
    val amountCents: Long,
    val payee: String,
)

/**
 * 原生侧支付成功页文本解析器（与 Flutter 端 PaymentTextParser 规则保持一致）
 */
object PaymentTextParser {
    private val successSignals = listOf(
        "支付成功",
        "付款成功",
        "交易成功",
        "转账成功",
        "已支付",
        "缴费成功",
        "扣款成功",
    )

    private val ignoreScreenSignals = listOf(
        "提现成功",
        "提现申请已提交",
        "充值成功",
        "转入余额宝",
        "余额宝转入成功",
        "转入零钱通",
        "零钱通转入成功",
        "还信用卡成功",
        "信用卡还款成功",
        "账单详情",
    )

    private val payeeNoiseExact = setOf(
        "支付成功", "付款成功", "交易成功", "转账成功", "缴费成功",
        "已完成", "完成", "关闭", "返回", "返回商家", "查看账单", "查看详情",
        "支付方式", "付款方式", "支付时间", "收款方", "收款人", "商品",
        "零钱", "零钱通", "花呗", "余额宝", "账户余额", "微信支付", "支付宝",
        "优惠", "立减", "随机立减", "积分", "蚂蚁积分", "支付有礼", "摇一摇",
    )

    private val payeeNoiseContains = listOf(
        "支付成功", "付款成功", "交易成功", "转账成功", "已优惠", "立减",
        "红包抵扣", "商家优惠", "积分", "支付方式", "付款方式", "点击查看",
        "关注公众号", "领福利", "立即领取", "抽奖", "支付有礼", "蚂蚁森林",
        "能量", "使用", "余额", "花呗", "零钱", "储蓄卡", "信用卡", "银行(", "银行（",
    )

    private val currencyLineRegex = Regex("""^[¥￥Yy]?\s*[-+]?\s*(\d{1,6}(?:,\d{3})*(?:\.\d{1,2})?)\s*元?$""")
    private val plainDecimalRegex = Regex("""^(\d{1,6}\.\d{2})$""")
    private val inlineCurrencyRegex = Regex("""[¥￥]\s*(\d{1,6}(?:,\d{3})*(?:\.\d{1,2}))""")
    private val labeledPayeeRegex = Regex("""^(?:收款方|收款人|商户名称|商家|付款给|已付款给|转给)\s*[:：]?\s*(.+)$""")
    private val digitsOrSymbolsOnlyRegex = Regex("""^[¥￥Yy\d.,:：\-\s元/]+$""")

    fun hasSuccessSignal(text: String): Boolean {
        return successSignals.any { text.contains(it) }
    }

    // 只用于后台。单独的结果行才能作为依据，不能把「未支付成功」或广告当作成功。
    internal fun isAutomaticResult(text: String): Boolean =
        ignoreScreenSignals.none { text.contains(it) } &&
            text.lineSequence().any { it.trim() in successSignals }

    fun parse(
        rawText: String,
        packageHint: String = "",
        requireSuccessSignal: Boolean = true,
    ): NativeParsedPayment? {
        val normalized = rawText.replace("\r\n", "\n").replace("\r", "\n").trim()
        if (normalized.isEmpty()) return null

        if (ignoreScreenSignals.any { normalized.contains(it) }) {
            return null
        }

        if (requireSuccessSignal && !hasSuccessSignal(normalized)) {
            return null
        }

        val lines = normalized.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null

        val lowerPkg = packageHint.lowercase()
        val platformCode = when {
            lowerPkg.contains("tencent.mm") || lowerPkg == "wechat" -> "wechat"
            lowerPkg.contains("alipay") -> "alipay"
            normalized.contains("支付宝") || normalized.contains("花呗") || normalized.contains("余额宝") -> "alipay"
            normalized.contains("微信支付") || normalized.contains("零钱") -> "wechat"
            else -> "unknown"
        }

        val platformLabel = when (platformCode) {
            "wechat" -> "微信"
            "alipay" -> "支付宝"
            else -> "支付"
        }
        val preferredAccountName = when (platformCode) {
            "wechat" -> "微信"
            "alipay" -> "支付宝"
            else -> ""
        }

        val amountMatch = extractMainAmount(lines) ?: return null
        val isIncome = normalized.contains("收款成功") || normalized.contains("已收款")
        val typeCode = if (isIncome) "income" else "expense"
        val payee = extractPayee(lines, amountMatch.second)

        return NativeParsedPayment(
            platformCode = platformCode,
            platformLabel = platformLabel,
            preferredAccountName = preferredAccountName,
            typeCode = typeCode,
            amountCents = amountMatch.first,
            payee = payee,
        )
    }

    private fun extractMainAmount(lines: List<String>): Pair<Long, Int>? {
        var fallback: Pair<Long, Int>? = null
        for (i in lines.indices) {
            val line = lines[i]
            if (isDiscountLine(line)) continue

            val strict = currencyLineRegex.find(line)
            if (strict != null) {
                val hasSymbolOrDot = line.contains('¥') || line.contains('￥') ||
                    line.contains('元') || line.contains('.')
                if (hasSymbolOrDot) {
                    val cents = parsePositiveCents(strict.groupValues[1])
                    if (cents != null && cents <= 50_000_000L) {
                        return cents to i
                    }
                }
            }

            val plain = plainDecimalRegex.find(line)
            if (plain != null) {
                val cents = parsePositiveCents(plain.groupValues[1])
                if (cents != null && cents <= 50_000_000L && fallback == null) {
                    fallback = cents to i
                }
            }

            val inline = inlineCurrencyRegex.find(line)
            if (inline != null) {
                val cents = parsePositiveCents(inline.groupValues[1])
                if (cents != null && cents <= 50_000_000L && fallback == null) {
                    fallback = cents to i
                }
            }
        }
        return fallback
    }

    private fun isDiscountLine(line: String): Boolean {
        return line.contains("优惠") || line.contains("立减") ||
            line.contains("抵扣") || line.contains("红包") ||
            line.contains("满减") || line.contains("返现") ||
            line.contains("手续费")
    }

    private fun parsePositiveCents(raw: String): Long? {
        val cleaned = raw.replace(",", "").trim()
        val value = cleaned.toDoubleOrNull() ?: return null
        if (value <= 0.0) return null
        val cents = (value * 100.0).roundToLong()
        return if (cents > 0L) cents else null
    }

    private fun extractPayee(lines: List<String>, amountIdx: Int): String {
        for (i in lines.indices) {
            val line = lines[i]
            val labeled = labeledPayeeRegex.find(line)
            if (labeled != null) {
                val candidate = cleanPayee(labeled.groupValues[1])
                if (isValidPayee(candidate)) return candidate
            }
            if ((line == "收款方" || line == "收款人" || line == "商家") && i + 1 < lines.size) {
                val next = cleanPayee(lines[i + 1])
                if (isValidPayee(next)) return next
            }
        }

        for (offset in listOf(-1, 1, -2, 2)) {
            val idx = amountIdx + offset
            if (idx !in lines.indices) continue
            val candidate = cleanPayee(lines[idx])
            if (isValidPayee(candidate)) return candidate
        }
        return ""
    }

    private fun cleanPayee(raw: String): String {
        return raw.replace(Regex("""^[>》•·\-\s]+"""), "")
            .replace(Regex("""[>》\s]+$"""), "")
            .trim()
    }

    private fun isValidPayee(text: String): Boolean {
        if (text.length < 2 || text.length > 36) return false
        if (payeeNoiseExact.contains(text)) return false
        if (payeeNoiseContains.any { text.contains(it) }) return false
        if (digitsOrSymbolsOnlyRegex.matches(text)) return false
        return true
    }

    fun formatYuan(cents: Long): String {
        val absVal = kotlin.math.abs(cents)
        val yuan = absVal / 100
        val fen = absVal % 100
        return String.format(Locale.US, "%d.%02d", yuan, fen)
    }
}

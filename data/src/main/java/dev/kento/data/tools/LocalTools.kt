package dev.kento.data.tools

import dev.kento.core.text.tr
import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/** Bounded decimal expression parser. No embedded scripting engine, names or dynamic evaluation. */
internal object Calculator {
    private val mc = MathContext.DECIMAL128
    private val hundred = BigDecimal(100)
    private val number = Regex("""(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[Ee][+-]?[0-9]{1,3})?""")

    fun calculate(raw: String): String {
        require(raw.length in 1..1024)
        return Parser(raw.replace('×', '*').replace('÷', '/').replace('−', '-')).evaluate()
            .stripTrailingZeros().toPlainString()
    }

    private fun BigDecimal.bound(): BigDecimal {
        require(scale() in -2048..2048 && precision() <= 128)
        return this
    }

    private class Parser(val text: String) {
        var at = 0
        var depth = 0
        private fun skip() { while (at < text.length && text[at].isWhitespace()) at++ }
        private fun take(c: Char): Boolean {
            skip()
            if (text.getOrNull(at) != c) return false
            at++
            return true
        }

        fun evaluate(): BigDecimal {
            val value = sum()
            skip()
            require(at == text.length)
            return value.bound()
        }

        private fun sum(): BigDecimal {
            var value = product()
            while (true) {
                val add = when { take('+') -> true; take('-') -> false; else -> return value }
                // A lone percentage after +/- is relative: 200 + 10% = 220.
                val start = at
                val next = product()
                val operand = text.substring(start, at).trim()
                val relative = operand.endsWith('%') && number.matches(operand.dropLast(1).trim())
                val amount = if (relative) value.multiply(next, mc) else next
                value = (if (add) value.add(amount, mc) else value.subtract(amount, mc)).bound()
            }
        }

        private fun product(): BigDecimal {
            var value = unary()
            while (true) value = when {
                take('*') -> value.multiply(unary(), mc).bound()
                take('/') -> value.divide(unary(), mc).bound()
                else -> return value
            }
        }

        private fun unary(): BigDecimal {
            require(++depth <= 48)
            val value = when {
                take('-') -> unary().negate(mc)
                take('+') -> unary()
                else -> {
                    val base = primary()
                    val power = if (take('^')) {
                        val exponent = unary().intValueExact()
                        require(exponent in -1000..1000 && !(base.signum() == 0 && exponent <= 0))
                        base.pow(exponent, mc).bound()
                    } else base
                    if (take('%')) power.divide(hundred, mc) else power
                }
            }
            depth--
            return value.bound()
        }

        private fun primary(): BigDecimal {
            if (take('(')) return sum().also { require(take(')')) }
            skip()
            val start = at
            while (at < text.length && text[at].isLetter()) at++
            if (at > start) {
                val name = text.substring(start, at).lowercase()
                require(take('('))
                val a = sum()
                val b = if (take(',')) sum() else null
                require(take(')'))
                return if (b != null) when (name) {
                    "min" -> a.min(b)
                    "max" -> a.max(b)
                    "round" -> a.setScale(b.intValueExact().also { require(it in -32..32) }, RoundingMode.HALF_UP)
                    else -> error("Unknown function")
                } else when (name) {
                    "abs" -> a.abs()
                    "sqrt" -> {
                        require(a.signum() >= 0)
                        // BigDecimal.sqrt is not available on older Android versions.
                        if (a.signum() == 0) BigDecimal.ZERO else {
                            var x = BigDecimal.ONE.scaleByPowerOfTen((a.precision() - a.scale()) / 2)
                            repeat(12) { x = x.add(a.divide(x, mc), mc).divide(BigDecimal(2), mc) }
                            x
                        }
                    }
                    "round" -> a.setScale(0, RoundingMode.HALF_UP)
                    else -> error("Unknown function")
                }
            }
            val literal = number.find(text, at)?.takeIf { it.range.first == at && it.value.length <= 96 }
                ?: error("Number expected")
            at += literal.value.length
            return BigDecimal(literal.value, mc).bound()
        }
    }
}

private data class UnitDef(val kind: String, val factor: BigDecimal)
private val units = buildMap {
    fun family(kind: String, entries: String) {
        entries.split(" ").forEach { part ->
            put(part.substringBefore(':'), UnitDef(kind, part.substringAfter(':').toBigDecimal()))
        }
    }
    family("length", "mm:0.001 cm:0.01 m:1 km:1000 in:0.0254 ft:0.3048 yd:0.9144 mi:1609.344")
    family("weight", "mg:0.000001 g:0.001 kg:1 t:1000 oz:0.028349523125 lb:0.45359237")
    family("time", "ms:0.001 s:1 min:60 h:3600 d:86400")
    family("volume", "ml:0.001 l:1 m3:1000 gal-us:3.785411784")
    family("area", "cm2:0.0001 m2:1 km2:1000000 ha:10000 acre:4046.8564224")
    family("speed", "m/s:3.6 km/h:1 mph:1.609344")
    family("data", "B:1 KB:1000 MB:1000000 GB:1000000000 KiB:1024 MiB:1048576 GiB:1073741824")
    family("temp", "C:1 F:1 K:1")
}

internal fun convert(value: String, from: String, to: String): String {
    require(value.length in 1..96)
    val x = BigDecimal(value, MathContext.DECIMAL128)
    require(x.scale() in -512..512)
    val a = units.getValue(from)
    val b = units.getValue(to)
    require(a.kind == b.kind)
    val mc = MathContext.DECIMAL128
    val result = if (a.kind == "temp") {
        val kelvin = BigDecimal("273.15")
        val freeze = BigDecimal(32)
        val ratio = BigDecimal("1.8")
        val c = when (from) { "F" -> (x - freeze).divide(ratio, mc); "K" -> x - kelvin; else -> x }
        require(c >= -kelvin)
        when (to) { "F" -> c.multiply(ratio, mc) + freeze; "K" -> c + kelvin; else -> c }
    } else x.multiply(a.factor, mc).divide(b.factor, mc)
    return result.stripTrailingZeros().toPlainString()
}

private class LocalTool(
    override val name: String,
    val label: String,
    description: String,
    fields: List<String>,
    required: List<String> = fields,
    val compute: (JsonObject) -> String
) : ChatTool {
    override val schema = functionSchema(name, description, required) {
        fields.forEach { putJsonObject(it) { put("type", "string") } }
    }
    override fun status(args: JsonObject) = label
    override suspend fun run(args: JsonObject): ToolOutput = try {
        ToolOutput(buildJsonObject { put("result", compute(args)) }.toString())
    } catch (_: RuntimeException) {
        throw ToolRefusal("Invalid arguments or arithmetic outside the supported range for $name")
    }
}

internal fun localTools(clock: Clock = Clock.systemDefaultZone()): List<ChatTool> = listOf(
    LocalTool("calculate", tr("Вычисляю"), "Evaluate a decimal expression. Use + - * / ^ %, parentheses, abs, sqrt, min, max, round. " +
        "Use decimal points and commas between arguments. 200 + 10% means 220.", listOf("expression")) {
        Calculator.calculate(it.text("expression").orEmpty())
    },
    LocalTool("convert_units", tr("Перевожу единицы"), "Convert between units of the same type. " +
        "Exact case-sensitive symbols: " + units.keys.joinToString(", "), listOf("value", "from", "to")) {
        convert(it.text("value").orEmpty(), it.text("from").orEmpty(), it.text("to").orEmpty())
    },
    LocalTool("date_time", tr("Проверяю дату"), "Current date and time, optionally in an IANA time zone. " +
        "For a signed day difference provide both start and end as YYYY-MM-DD.", listOf("zone", "start", "end"), emptyList()) {
        val start = it.text("start")
        val end = it.text("end")
        if (start == null && end == null) ZonedDateTime.now(clock.withZone(it.text("zone")?.let { zone -> ZoneId.of(zone) } ?: clock.zone)).toString()
        else ChronoUnit.DAYS.between(LocalDate.parse(requireNotNull(start)), LocalDate.parse(requireNotNull(end))).toString()
    }
)

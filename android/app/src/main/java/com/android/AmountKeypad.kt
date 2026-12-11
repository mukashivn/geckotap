package com.android

/** Pure entry rules for the Receive keypad. The result still goes through [ReceiveModel.parseAmountInput] before use. */
object AmountKeypad {
    const val BACKSPACE = "<"
    private const val MAX_WHOLE = 3

    fun press(current: String, key: String): String = when {
        key == BACKSPACE -> current.dropLast(1)
        key == "." -> if ('.' in current) current else if (current.isEmpty()) "0." else "$current."
        key.length == 1 && key[0].isDigit() -> {
            val whole = current.substringBefore('.')
            val frac = current.substringAfter('.', "")
            when {
                current == "0" -> key
                '.' in current -> if (frac.length >= ReceiveModel.DECIMALS) current else current + key
                whole.length >= MAX_WHOLE -> current
                else -> current + key
            }
        }
        else -> current
    }

    fun display(current: String): String = current.ifEmpty { "0" }
}

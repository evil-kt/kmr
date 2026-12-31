package example

fun <T> identity(value: T): T = value
fun <T> describe(value: T): T = value
fun describe(value: Int): String = "int=$value"

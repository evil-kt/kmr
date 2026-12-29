package books

import dart.catalog.findTitle
import dart.catalog.available

fun read() = findTitle(42L) ?: "Unknown"
fun checkCode() = available("ISBN")

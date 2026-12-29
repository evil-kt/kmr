package shelf

import dev.kjs.tables.hello as greet
import dev.kjs.tables.twice

class Book(val title: String)

fun selected() = Book(greet("Ada"))
fun title() = selected().title
fun total() = twice(21.0)

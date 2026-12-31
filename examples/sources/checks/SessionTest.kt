import dev.evilkt.kmr.compiler.BindingId
import dev.evilkt.kmr.compiler.ExternalId
import dev.evilkt.kmr.compiler.LinkName
import dev.evilkt.kmr.compiler.ProjectionSession
import kotlin.test.Test
import kotlin.test.assertEquals

class SessionTest {
    @Test fun reusesResultsUsingTheConsumerMonitor() {
        val session = ProjectionSession<String, Int>("demo", "main")
        val link = LinkName("app", "books", emptyList(), "function", "count")
        val id = BindingId(ExternalId("demo", "main", link), "call")
        assertEquals(42, session.resolve(id, "input", { 42 }))
        assertEquals(42, session.resolve(id, "input", { error("Expected a cache hit") }))
    }
}

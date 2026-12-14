package local.androidbackup.core

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun exportedJsonDistinguishesStagedAndCommittedItems() = runBlocking {
        val report = OperationReport(true, ExecutionStatus.CANCELLED, 0,
            listOf(ReportRow(ReportItemKind.FILE, ExecutionStatus.REUSED)))
        val file = report.export(folder.root.toPath(), ReportFormat.JSON)
        val json = Json.parseToJsonElement(Files.readString(file)).jsonObject
        assertEquals("Cancelled", json.getValue("result").jsonPrimitive.content)
        assertEquals(0, json.getValue("verified").jsonPrimitive.int)
        val item = json.getValue("details").jsonArray.single().jsonObject
        assertEquals("Incomplete", item.getValue("status").jsonPrimitive.content)
        assertTrue(item.getValue("retry").jsonPrimitive.content.contains("review"))
    }
}

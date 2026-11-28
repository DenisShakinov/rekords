package io.github.denisshakinov.rekords.indexeddb

import io.github.denisshakinov.rekords.core.Filter
import io.github.denisshakinov.rekords.core.RekordsStore
import io.github.denisshakinov.rekords.test.TestGameRekord
import io.github.denisshakinov.rekords.test.TestGameStateRekord
import io.github.denisshakinov.rekords.test.TestRekordsSchema
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals

/** The browser may close the database under an editor, which goes on working all the same. */
class IndexedDBClosedConnectionTest {

    @Test
    fun store_opens_the_database_again_after_the_browser_closed_it() = runTest {
        installFakeIndexedDB()
        val databaseName = "rekords-closed-connection-test"
        val store = RekordsStore(TestRekordsSchema()) { name = databaseName }
        store.putRekord(doom(title = "Doom")).getOrThrow()

        // Deleting the database from elsewhere sends the open connection a versionchange, on which
        // the wrapper closes it - as the browser closing it does.
        deleteDatabase(databaseName).await<JsAny?>()

        store.putRekord(doom(title = "Doom (after the close)")).getOrThrow()
        val doom = store.getRekord<TestGameRekord>(Filter.Equals(TestGameRekord.ID, 1)).getOrThrow()
        assertEquals(expected = "Doom (after the close)", actual = doom?.title)
    }

    private fun doom(title: String) = TestGameRekord(
        id = 1,
        title = title,
        releaseDate = LocalDate(1993, 12, 10),
        state = TestGameStateRekord(id = 3, name = "Completed"),
        properties = emptyList(),
    )
}

private fun deleteDatabase(name: String): Promise<JsAny?> = js("""new Promise(function (resolve, reject) {
    var request = indexedDB.deleteDatabase(name);
    request.onsuccess = function () { resolve(null); };
    request.onerror = function () { reject(request.error); };
    request.onblocked = function () { reject(new Error('the database stayed open')); };
})""")

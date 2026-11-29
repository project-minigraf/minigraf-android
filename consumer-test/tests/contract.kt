// The consumer contract every binding checks (spec §4): in memory, file-backed
// across a reopen, prepared queries, set values, user functions, and the error
// type for invalid Datalog.
package io.github.project_minigraf.consumer

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import io.github.project_minigraf.minigraf.IncomingRef
import io.github.project_minigraf.minigraf.IncomingRefBudget
import io.github.project_minigraf.minigraf.IncomingRefs
import io.github.project_minigraf.minigraf.MiniGrafWriteTransaction
import io.github.project_minigraf.minigraf.MiniGrafAccumulator
import io.github.project_minigraf.minigraf.MiniGrafAggregate
import io.github.project_minigraf.minigraf.MiniGrafDb
import io.github.project_minigraf.minigraf.MiniGrafException
import io.github.project_minigraf.minigraf.MiniGrafPredicate
import io.github.project_minigraf.minigraf.MiniGrafValue
import io.github.project_minigraf.minigraf.OVERRIDABLE_DEFAULTS
import io.github.project_minigraf.minigraf.OpenOptions
import io.github.project_minigraf.minigraf.Overridable
import io.github.project_minigraf.minigraf.TxOptions
import io.github.project_minigraf.minigraf.beginWrite
import io.github.project_minigraf.minigraf.execute

@RunWith(AndroidJUnit4::class)
class Contract {
    private val query = "(query [:find ?n :where [?e :name ?n]])"

    private fun names(json: String): List<String> {
        val rows = JSONObject(json).getJSONArray("results")
        return (0 until rows.length()).map { rows.getJSONArray(it).getString(0) }
    }

    @Test
    fun inMemory() {
        val db = MiniGrafDb.openInMemory()
        db.execute("""(transact [[:alice :name "Alice"]])""")
        assertEquals(listOf("Alice"), names(db.execute(query)))
        db.close()
    }

    @Test
    fun fileBackedSurvivesReopen() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File(cache, "contract-${System.nanoTime()}").apply { mkdirs() }
        val path = File(dir, "test.graph").path

        val db = MiniGrafDb.open(path)
        db.execute("""(transact [[:bob :name "Bob"]])""")
        db.checkpoint()
        db.close()

        val reopened = MiniGrafDb.open(path)
        assertEquals(listOf("Bob"), names(reopened.execute(query)))
        reopened.close()
        dir.deleteRecursively()
    }

    @Test
    fun preparedQueryRunsWithPlainAndTypedValues() {
        val db = MiniGrafDb.openInMemory()
        db.execute("""(transact [[:alice :name "Alice"] [:bob :name "Bob"]])""")
        val pq = db.prepare("(query [:find ?n :where [?e :name \$name] [?e :name ?n]])")
        for (name in listOf("Alice", "Bob")) {
            assertEquals(listOf(name), names(pq.execute("name" to name)))
        }
        assertEquals(listOf("Alice"), names(pq.execute("name" to MiniGrafValue.Text("Alice"))))
        val e = assertThrows(MiniGrafException.Api::class.java) { pq.execute() }
        assertEquals("[API-022]", e.msg.take(9))
        pq.close()
        db.close()
    }

    @Test
    fun setValuesComeBackAndBind() {
        val db = MiniGrafDb.openInMemory()
        db.execute("""(transact [[:alice :tags #{1 :k "x"}] [:alice :name "Alice"]])""")
        val tags = JSONObject(db.execute("(query [:find ?t :where [?e :tags ?t]])"))
            .getJSONArray("results").getJSONArray(0).getJSONArray(0)
        assertEquals("""["x",1,":k"]""", tags.toString())
        val member = db.prepare("(query [:find ?n :where [?e :tags ?t] [(in? 1 \$s)] [?e :name ?n]])")
        assertEquals(listOf("Alice"), names(member.execute("s" to setOf(1, 2))))
        val equal = db.prepare("(query [:find ?n :where [?e :tags \$s] [?e :name ?n]])")
        assertEquals(listOf("Alice"), names(equal.execute("s" to setOf(1, "x", MiniGrafValue.Keyword(":k")))))
        val e = assertThrows(MiniGrafException.Api::class.java) { member.execute("s" to setOf(setOf(1))) }
        assertEquals("[API-021]", e.msg.take(9))
        member.close()
        equal.close()
        db.close()
    }

    @Test
    fun userPredicateAndAggregate() {
        val db = MiniGrafDb.openInMemory()
        db.execute("""(transact [[:alice :name "Alice"] [:alice :age 30] [:bob :name "Bob"] [:bob :age 12]])""")
        db.registerPredicate("adult?", object : MiniGrafPredicate {
            override fun test(value: MiniGrafValue): Boolean = (value as MiniGrafValue.Int64).value >= 18
        })
        db.registerAggregate("product", object : MiniGrafAggregate {
            override fun accumulator(): MiniGrafAccumulator = object : MiniGrafAccumulator {
                private var product = 1L
                override fun step(value: MiniGrafValue) {
                    val n = (value as MiniGrafValue.Int64).value
                    if (n == 0L) throw IllegalArgumentException("zero")
                    product *= n
                }
                override fun finish(count: Long): MiniGrafValue = MiniGrafValue.Int64(product)
            }
        })
        assertEquals(listOf("Alice"), names(db.execute("(query [:find ?n :where [?e :age ?a] [(adult? ?a)] [?e :name ?n]])")))
        val product = JSONObject(db.execute("(query [:find (product ?a) :where [?e :age ?a]])"))
            .getJSONArray("results").getJSONArray(0).getLong(0)
        assertEquals(360L, product)
        db.execute("(transact [[:carol :age 0]])")
        val e = assertThrows(MiniGrafException.Query::class.java) {
            db.execute("(query [:find (product ?a) :where [?e :age ?a]])")
        }
        assertEquals("[QRY-014]", e.msg.take(9))
        assertTrue(e.msg.contains("zero"))
        db.close()
    }

    // minigraf#872: the override list, the new open options and the prepared setters.
    @Test
    fun overridesOptionsAndSetters() {
        assertEquals(
            listOf(Overridable.MAX_DERIVED_FACTS, Overridable.MAX_RESULTS, Overridable.MAX_ITERATIONS),
            OVERRIDABLE_DEFAULTS,
        )
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File(cache, "overrides-${System.nanoTime()}").apply { mkdirs() }
        val options = OpenOptions(
            allowOverrides = listOf(Overridable.QUERY_MEMORY_LIMIT),
            transactionChunkFacts = 2,
            maxIterations = 1_000,
        )
        val db = MiniGrafDb.openWithOptions(File(dir, "o.graph").path, options)
        db.execute("(transact [[:a :edge :b] [:b :edge :c] [:c :edge :d] [:d :edge :e]])")
        db.execute("(rule [(reach ?x ?y) [?x :edge ?y]])")
        db.execute("(rule [(reach ?x ?y) [?x :edge ?z] (reach ?z ?y)])")
        val reach = "(query [:find ?x ?y :where (reach ?x ?y)])"
        val e = assertThrows(MiniGrafException.Api::class.java) {
            db.execute("(query [:find ?x ?y :where (reach ?x ?y) :max-derived-facts 100])")
        }
        assertEquals("[API-025]", e.msg.take(9))
        val rows = { json: String -> JSONObject(json).getJSONArray("results").length() }
        assertEquals(10, rows(db.execute("(query [:find ?x ?y :where (reach ?x ?y) :query-memory-limit 1000000])")))

        val pq = db.prepare(reach)
        val derived = pq.withMaxIterations(1)
        val limited = assertThrows(MiniGrafException.Other::class.java) { derived.execute() }
        assertEquals("[INT-020]", limited.msg.take(9))
        assertEquals(10, rows(pq.execute()))
        assertEquals(10, rows(derived.withMaxIterations(Long.MAX_VALUE).execute()))
        derived.close()
        pq.close()
        db.close()
        dir.deleteRecursively()
    }

    // minigraf#824: write transactions through the built AAR.
    @Test
    fun writeTransactions() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File(cache, "tx-${System.nanoTime()}").apply { mkdirs() }
        val path = File(dir, "tx.graph").path
        val names = "(query [:find ?n :where [?e :name ?n]])"
        val db = MiniGrafDb.open(path)
        db.execute("(transact [[:alice :name \"Alice\"]])")
        val tx = db.beginWrite(TxOptions(chunkFacts = 1000))
        tx.execute("(transact [[:bob :name \"Bob\"]])")
        assertTrue("the transaction reads its own write", tx.execute(names).contains("Bob"))
        tx.commit()
        val finished = assertThrows(MiniGrafException.Api::class.java) { tx.execute(names) }
        assertEquals("[API-018]", finished.msg.take(9))
        tx.close()
        assertThrows(IllegalStateException::class.java) {
            db.beginWrite().use { t ->
                t.execute("(transact [[:carol :name \"Carol\"]])")
                throw IllegalStateException("leave the block")
            }
        }
        assertFalse("an exception rolls back", db.execute(names).contains("Carol"))
        db.close()
        val again = MiniGrafDb.open(path)
        assertTrue("the commit survives reopen", again.execute(names).contains("Bob"))
        again.close()
        dir.deleteRecursively()
    }

    @Test
    fun invalidDatalogThrowsMiniGrafException() {
        val db = MiniGrafDb.openInMemory()
        assertThrows(MiniGrafException::class.java) { db.execute("(query [:find") }
        db.close()
    }

    private val incomingTarget = "82958a33-8334-5ef8-ae38-de39ce3fab69"
    private val incomingSource = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"

    private fun incomingLinks(tx: MiniGrafWriteTransaction): Set<IncomingRef> {
        val result = tx.incomingRefs(incomingTarget.uppercase(), 2, 100)
        return when (result) {
            is IncomingRefs.Complete -> {
                assertTrue(result.recordsExamined in 2L..100L)
                result.links.toSet()
            }
            is IncomingRefs.Exhausted -> throw AssertionError("expected complete")
        }
    }

    @Test
    fun incomingRefsOutcomesAndReopen() {
        val target = incomingTarget
        val source = incomingSource
        val expected = setOf(IncomingRef(source, ":edge"), IncomingRef(source, ":other"))
        val setup = """(transact [[#uuid "$source" :edge #uuid "$target"]
            [#uuid "$source" :other #uuid "$target"] [:alias :edge :target]])"""
        MiniGrafDb.openInMemory().use { db ->
            db.beginWrite().use { tx ->
                val empty = tx.incomingRefs(target, 0, 0) as IncomingRefs.Complete
                assertTrue(empty.links.isEmpty())
                assertEquals(0L, empty.recordsExamined)
                tx.execute(setup)
                for ((maxLinks, maxRecords, budget) in listOf(
                    Triple(1L, 100L, IncomingRefBudget.LINKS),
                    Triple(2L, 1L, IncomingRefBudget.RECORDS),
                    Triple(0L, 0L, IncomingRefBudget.RECORDS),
                )) {
                    when (val result = tx.incomingRefs(target, maxLinks, maxRecords)) {
                        is IncomingRefs.Complete -> throw AssertionError("expected exhausted")
                        is IncomingRefs.Exhausted -> {
                            assertEquals(budget, result.budget)
                            assertTrue(result.recordsExamined <= maxRecords)
                        }
                    }
                }
                assertEquals(expected, incomingLinks(tx))
                // This maximum also fits Android's 32-bit ABIs.
                assertEquals(expected, (tx.incomingRefs(target, 4_294_967_295L, 4_294_967_295L) as IncomingRefs.Complete).links.toSet())
                for ((id, links, records) in listOf(
                    Triple("invalid", 2L, 100L), Triple(target, -1L, 100L), Triple(target, 2L, -1L),
                )) {
                    val error = assertThrows(MiniGrafException.Api::class.java) { tx.incomingRefs(id, links, records) }
                    assertTrue(error.msg.startsWith("[API-017]"))
                }
                assertEquals(expected, incomingLinks(tx))
                tx.rollback()
                val error = assertThrows(MiniGrafException.Api::class.java) { tx.incomingRefs("invalid", -1, -1) }
                assertTrue(error.msg.startsWith("[API-018]"))
            }
            db.beginWrite().use { tx -> assertTrue((tx.incomingRefs(target, 0, 0) as IncomingRefs.Complete).links.isEmpty()) }
        }
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File(cache, "incoming-${System.nanoTime()}").apply { mkdirs() }
        try {
            val path = File(dir, "incoming.graph").path
            MiniGrafDb.open(path).use { db ->
                db.beginWrite().use { tx ->
                    tx.execute(setup)
                    tx.commit()
                    val error = assertThrows(MiniGrafException.Api::class.java) { tx.incomingRefs(target, 2, 100) }
                    assertTrue(error.msg.startsWith("[API-018]"))
                }
            }
            MiniGrafDb.open(path).use { db ->
                db.beginWrite().use { tx ->
                    assertEquals(expected, incomingLinks(tx))
                    tx.execute("""(retract [[#uuid "$source" :edge #uuid "$target"]])""")
                    assertEquals(setOf(IncomingRef(source, ":other")), incomingLinks(tx))
                }
                db.beginWrite().use { tx -> assertEquals(expected, incomingLinks(tx)) }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test(timeout = 10000)
    fun incomingRefsReentryBeforeValidation() {
        MiniGrafDb.openInMemory().use { db ->
            db.execute("(transact [[:probe :n 1]])")
            db.beginWrite().use { tx ->
                val seen = mutableListOf<String>()
                db.registerPredicate("incoming?", object : MiniGrafPredicate {
                    override fun test(value: MiniGrafValue): Boolean {
                        for ((target, links, records) in listOf(
                            Triple(incomingTarget, 2L, 100L), Triple("invalid", -1L, -1L),
                        )) {
                            val error = assertThrows(MiniGrafException.Other::class.java) { tx.incomingRefs(target, links, records) }
                            seen += error.msg.take(9)
                        }
                        return true
                    }
                })
                tx.execute("(query [:find ?n :where [?e :n ?n] [(incoming? ?n)]])")
                assertEquals(listOf("[INT-001]", "[INT-001]"), seen)
                assertTrue((tx.incomingRefs(incomingTarget, 0, 0) as IncomingRefs.Complete).links.isEmpty())
                tx.commit()
            }
        }
    }
}

package kronstadt.buildlogic

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ContractPartitionTest {

    @Test
    fun `classes are dealt round-robin in order of their fully qualified names`() {
        val classes = listOf("c.C", "a.A", "e.E", "b.B", "d.D")

        assertEquals(listOf("a.A", "c.C", "e.E"), ContractPartition(1, 2).select(classes))
        assertEquals(listOf("b.B", "d.D"), ContractPartition(2, 2).select(classes))
    }

    @Test
    fun `partitions 1 to count are disjoint and together run every class`() {
        val lists = listOf(
            listOf("kronstadt.lsp.OnlyContractTest"),
            listOf("b.B", "a.A", "c.C"),
            (1..13).map { "kronstadt.lsp.Class${it}ContractTest" }.shuffled(Random(221)),
        )
        for (classes in lists) {
            for (count in 1..6) {
                val partitions = (1..count).map { ContractPartition(it, count).select(classes) }

                assertEquals(classes.size, partitions.sumOf { it.size }, "$count partitions of $classes overlap or miss a class")
                assertEquals(classes.toSet(), partitions.flatten().toSet(), "$count partitions of $classes")
            }
        }
    }

    @Test
    fun `with more partitions than classes, the extra partitions run nothing`() {
        val classes = listOf("b.B", "a.A")

        assertEquals(listOf(listOf("a.A"), listOf("b.B"), emptyList(), emptyList()), (1..4).map { ContractPartition(it, 4).select(classes) })
    }

    @Test
    fun `parses index slash count`() {
        assertEquals(ContractPartition(2, 4), ContractPartition.parse("2/4"))
        assertEquals(ContractPartition(1, 1), ContractPartition.parse("1/1"))
    }

    @Test
    fun `an invalid value fails naming the expected form`() {
        for (value in listOf("0/4", "5/4", "2/0", "abc", "2", "", "-1/4", "2/4/1", " 2/4")) {
            val error = assertFailsWith<IllegalArgumentException>(value) { ContractPartition.parse(value) }

            assertEquals(
                "-PcontractPartition must be <index>/<count> with 1 <= index <= count, e.g. 2/4, but was '$value'",
                error.message,
            )
        }
    }
}

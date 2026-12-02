package kronstadt.buildlogic

/** Partition [index] of [count] of a module's contract test classes, as `-PcontractPartition=<index>/<count>` gives it. */
data class ContractPartition(val index: Int, val count: Int) {

    /** The [classes] (fully qualified names) this partition runs: sorted by name, the one at 0-based position i goes to partition (i % count) + 1. */
    fun select(classes: Collection<String>): List<String> =
        classes.sorted().filterIndexed { i, _ -> i % count + 1 == index }

    companion object {
        /** Parses `<index>/<count>`, with 1 <= index <= count; anything else throws [IllegalArgumentException]. */
        fun parse(value: String): ContractPartition {
            val numbers = Regex("""(\d+)/(\d+)""").matchEntire(value)?.groupValues?.drop(1)?.map { it.toIntOrNull() }
            val index = numbers?.get(0)
            val count = numbers?.get(1)
            require(index != null && count != null && index in 1..count) {
                "-PcontractPartition must be <index>/<count> with 1 <= index <= count, e.g. 2/4, but was '$value'"
            }
            return ContractPartition(index, count)
        }
    }
}

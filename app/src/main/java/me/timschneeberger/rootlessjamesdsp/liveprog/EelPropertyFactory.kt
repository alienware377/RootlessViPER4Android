package me.timschneeberger.rootlessjamesdsp.liveprog

object EelPropertyFactory {
    // A line is offered to the number range first, then to the list.
    private val typeOrder: List<IPropertyCompanion> = listOf(
        EelNumberRangeProperty.Companion,
        EelListProperty.Companion
    )

    fun create(line: String, contents: String): EelBaseProperty? {
        typeOrder.forEach { factory ->
            factory.parse(line, contents)?.let { return it }
        }
        return null
    }
}

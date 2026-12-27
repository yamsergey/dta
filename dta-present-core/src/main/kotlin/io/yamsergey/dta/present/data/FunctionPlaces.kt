package io.yamsergey.dta.present.data

import io.yamsergey.dta.protocol.data.PropertyInfo

/**
 * Where a property's value holds a function instead of a value of the app, as paths inside it (empty: the whole of it).
 * D-378: by the property's kind and the marks the app gives ([PropertyInfo.nonValues]), never by the text: a string of the
 * app may read "→ function" too. The marks name a reference's class as well; only a marked place that reads as a function
 * is drawn as one.
 */
object FunctionPlaces {
    fun of(p: PropertyInfo): List<List<String>> =
        if (p.kind == "reference") { if (p.type == "function") listOf(emptyList()) else emptyList() } else p.nonValues.orEmpty()
}

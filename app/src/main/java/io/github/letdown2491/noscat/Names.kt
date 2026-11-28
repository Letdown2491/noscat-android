package io.github.letdown2491.noscat

import java.io.File

/** The file a partial stands for: noscat 0.8.0 names partials
 * `<name>.<12 hex>.noscat-part` (one per file content), earlier ones
 * `<name>.noscat-part`. */
fun partialShownName(path: String): String =
    File(path).name.replace(Regex("""(\.[0-9a-f]{12})?\.noscat-part$"""), "")

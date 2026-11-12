package org.kgit.cli.js

@JsModule("node:os")
internal external object NodeOs {
    fun tmpdir(): String
}

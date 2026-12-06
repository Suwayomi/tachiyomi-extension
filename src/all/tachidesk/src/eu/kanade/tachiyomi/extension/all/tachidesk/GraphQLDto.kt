package eu.kanade.tachiyomi.extension.all.tachidesk

import kotlinx.serialization.Serializable

@Serializable
class Error(val message: String)

@Serializable
class Outer(val errors: List<Error>)

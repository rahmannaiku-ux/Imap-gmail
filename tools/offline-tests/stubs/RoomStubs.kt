// Test-only stand-ins for the two Room annotations used by Models.kt, so the REAL Models.kt
// compiles on a plain JVM. Not part of the app.
package androidx.room

@Target(AnnotationTarget.CLASS)
annotation class Entity(val tableName: String = "", val primaryKeys: Array<String> = [])

@Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY)
annotation class PrimaryKey(val autoGenerate: Boolean = false)

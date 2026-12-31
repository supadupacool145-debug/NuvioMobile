@file:Suppress("unused","UNUSED_PARAMETER")
package android.content
import java.io.File
open class Context(val cacheDir: File) {
  val applicationContext get() = this
  val filesDir: File get() = cacheDir
  private val services = HashMap<Class<*>, Any>()
  fun <T: Any> put(c: Class<T>, v: T) { services[c]=v }
  @Suppress("UNCHECKED_CAST") fun <T> getSystemService(c: Class<T>): T = services[c] as T
}

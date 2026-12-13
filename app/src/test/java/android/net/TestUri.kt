package android.net

/**
 * A Uri for JVM tests, where android.jar's own throws on every call: made
 * without its constructor, compared by identity, and otherwise empty.
 */
class TestUri private constructor() : Uri() {
    override fun buildUpon(): Builder? = null
    override fun getAuthority(): String? = null
    override fun getEncodedAuthority(): String? = null
    override fun getEncodedFragment(): String? = null
    override fun getEncodedPath(): String? = null
    override fun getEncodedQuery(): String? = null
    override fun getEncodedSchemeSpecificPart(): String? = null
    override fun getEncodedUserInfo(): String? = null
    override fun getFragment(): String? = null
    override fun getHost(): String? = null
    override fun getLastPathSegment(): String? = null
    override fun getPath(): String? = null
    override fun getPathSegments(): MutableList<String> = mutableListOf()
    override fun getPort(): Int = -1
    override fun getQuery(): String? = null
    override fun getScheme(): String? = null
    override fun getSchemeSpecificPart(): String? = null
    override fun getUserInfo(): String? = null
    override fun isHierarchical(): Boolean = false
    override fun isRelative(): Boolean = false
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
    override fun toString(): String = "test:" + hashCode()
    override fun describeContents(): Int = 0
    override fun writeToParcel(parcel: android.os.Parcel, flags: Int) = Unit

    companion object {
        /** Through Unsafe, by reflection: android.jar hides it from the compiler, not from the JVM running the tests. */
        fun create(): Uri {
            val unsafe = Class.forName("sun.misc.Unsafe")
            val instance = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            return unsafe.getMethod("allocateInstance", Class::class.java).invoke(instance, TestUri::class.java) as Uri
        }
    }
}

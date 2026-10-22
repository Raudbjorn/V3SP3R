package dex

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/** A method referenced from dex bytecode, e.g. `java.util.List.removeFirst`. */
data class MethodRef(val owner: String, val name: String) {
    override fun toString() = "$owner.$name"
}

/** Reads the method_ids table of a dex file: every method the bytecode defines or invokes. */
object DexMethodRefs {
    private const val HEADER_SIZE = 0x70

    fun read(dex: ByteArray): Set<MethodRef> {
        val buf = ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN)
        check(dex.size >= HEADER_SIZE && String(dex, 0, 4, Charsets.US_ASCII) == "dex\n") { "Not a dex file" }
        val stringIdsOff = buf.getInt(0x3C)
        val typeIdsOff = buf.getInt(0x44)
        val methodIdsSize = buf.getInt(0x58)
        val methodIdsOff = buf.getInt(0x5C)

        fun string(index: Int): String {
            var pos = buf.getInt(stringIdsOff + index * 4)
            while (dex[pos].toInt() and 0x80 != 0) pos++ // skip uleb128 utf16 length
            pos++
            val end = generateSequence(pos) { it + 1 }.first { dex[it].toInt() == 0 }
            return String(dex, pos, end - pos, Charsets.UTF_8) // MUTF-8 equals UTF-8 for descriptors
        }
        fun type(index: Int) = string(buf.getInt(typeIdsOff + index * 4))

        return (0 until methodIdsSize).mapTo(HashSet()) { i ->
            val base = methodIdsOff + i * 8
            val owner = type(buf.getShort(base).toInt() and 0xFFFF)
            MethodRef(owner.removePrefix("L").removeSuffix(";").replace('/', '.'), string(buf.getInt(base + 4)))
        }
    }

    fun readApk(apk: File): Set<MethodRef> = ZipFile(apk).use { zip ->
        zip.entries().asSequence()
            .filter { Regex("classes\\d*\\.dex").matches(it.name) }
            .flatMap { entry -> read(zip.getInputStream(entry).use { it.readBytes() }) }
            .toSet()
    }
}

/**
 * Java 21 SequencedCollection/SequencedMap members. compileSdk 35 exposes them, so Kotlin
 * calls like `mutableList.removeFirst()` can bind to them, but they only exist on API 35+.
 * Pre-existing members with the same names (Deque.removeFirst, TreeMap.firstEntry, ...) are allowed.
 */
object SequencedApis {
    const val INTRODUCED_API = 35

    private val COLLECTION_MEMBERS = setOf("addFirst", "addLast", "getFirst", "getLast", "removeFirst", "removeLast", "reversed")
    private val MAP_MEMBERS = setOf("putFirst", "putLast", "reversed", "sequencedKeySet", "sequencedValues", "sequencedEntrySet")
    private val MAP_ENTRY_MEMBERS = setOf("firstEntry", "lastEntry", "pollFirstEntry", "pollLastEntry")

    private val newMembers: Map<String, Set<String>> = buildMap {
        for (owner in listOf(
            "java.util.SequencedCollection", "java.util.SequencedSet", "java.util.Collection", "java.util.List",
            "java.util.AbstractCollection", "java.util.AbstractList", "java.util.ArrayList", "java.util.Vector",
            "java.util.Set", "java.util.LinkedHashSet", "java.util.SortedSet", "java.util.NavigableSet",
            "java.util.TreeSet", "java.util.concurrent.CopyOnWriteArrayList", "java.util.concurrent.ConcurrentSkipListSet"
        )) put(owner, COLLECTION_MEMBERS)
        // Deques and LinkedList already had the first/last methods; only reversed() is new.
        for (owner in listOf(
            "java.util.Deque", "java.util.ArrayDeque", "java.util.LinkedList", "java.util.concurrent.BlockingDeque",
            "java.util.concurrent.LinkedBlockingDeque", "java.util.concurrent.ConcurrentLinkedDeque"
        )) put(owner, setOf("reversed"))
        for (owner in listOf("java.util.SequencedMap", "java.util.Map", "java.util.LinkedHashMap", "java.util.SortedMap"))
            put(owner, MAP_MEMBERS + MAP_ENTRY_MEMBERS)
        // NavigableMap implementations already had the *Entry methods.
        for (owner in listOf("java.util.NavigableMap", "java.util.TreeMap", "java.util.concurrent.ConcurrentNavigableMap",
            "java.util.concurrent.ConcurrentSkipListMap")) put(owner, MAP_MEMBERS)
        put("java.util.Collections", setOf(
            "unmodifiableSequencedCollection", "unmodifiableSequencedSet", "unmodifiableSequencedMap", "newSequencedSetFromMap"
        ))
    }

    fun violations(refs: Collection<MethodRef>): List<MethodRef> =
        refs.filter { newMembers[it.owner]?.contains(it.name) == true }.sortedBy { it.toString() }
}

/** Fails the build when release bytecode references sequenced-collection APIs below their API level. */
abstract class VerifySequencedApiUsageTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty

    @get:Input
    abstract val minSdk: Property<Int>

    @TaskAction
    fun verify() {
        if (minSdk.get() >= SequencedApis.INTRODUCED_API) return
        val apks = apkDirectory.get().asFile.walkTopDown().filter { it.extension == "apk" }.toList()
        if (apks.isEmpty()) throw GradleException("No APK found in ${apkDirectory.get().asFile}")
        for (apk in apks) {
            val found = SequencedApis.violations(DexMethodRefs.readApk(apk))
            if (found.isNotEmpty()) throw GradleException(
                "${apk.name} calls Java 21 sequenced-collection APIs that only exist on API ${SequencedApis.INTRODUCED_API}+ " +
                    "(minSdk is ${minSdk.get()}); these crash with NoSuchMethodError on older devices:\n" +
                    found.joinToString("\n") { "  - $it" } +
                    "\nUse Kotlin stdlib equivalents (removeAt(0), first(), asReversed(), ...) or a kotlin.collections.ArrayDeque."
            )
            logger.lifecycle("${apk.name}: no API ${SequencedApis.INTRODUCED_API} sequenced-collection calls")
        }
    }
}

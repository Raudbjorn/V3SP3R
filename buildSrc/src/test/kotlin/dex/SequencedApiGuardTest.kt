package dex

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class SequencedApiGuardTest {
    /** Minimal dex containing only the header, string, type and method id tables. */
    private fun dexWith(vararg methods: Pair<String, String>): ByteArray {
        val strings = (methods.map { it.first } + methods.map { it.second }).distinct().sorted()
        val types = methods.map { it.first }.distinct().sorted()
        val stringIdsOff = 0x70
        val typeIdsOff = stringIdsOff + strings.size * 4
        val methodIdsOff = typeIdsOff + types.size * 4
        var dataOff = methodIdsOff + methods.size * 8
        val data = ByteArrayOutputStream()
        val buf = ByteBuffer.allocate(dataOff).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("dex\n035\u0000".toByteArray(Charsets.US_ASCII))
        buf.putInt(0x38, strings.size).putInt(0x3C, stringIdsOff)
        buf.putInt(0x40, types.size).putInt(0x44, typeIdsOff)
        buf.putInt(0x58, methods.size).putInt(0x5C, methodIdsOff)
        strings.forEachIndexed { i, s ->
            buf.putInt(stringIdsOff + i * 4, dataOff + data.size())
            val bytes = s.toByteArray()
            data.write(bytes.size); data.write(bytes); data.write(0)
        }
        types.forEachIndexed { i, t -> buf.putInt(typeIdsOff + i * 4, strings.indexOf(t)) }
        methods.forEachIndexed { i, (owner, name) ->
            buf.putShort(methodIdsOff + i * 8, types.indexOf(owner).toShort())
            buf.putInt(methodIdsOff + i * 8 + 4, strings.indexOf(name))
        }
        return buf.array() + data.toByteArray()
    }

    @Test fun readsMethodReferencesFromDex() {
        val refs = DexMethodRefs.read(dexWith("Ljava/util/List;" to "removeFirst", "Lcom/example/A;" to "run"))
        assertEquals(setOf(MethodRef("java.util.List", "removeFirst"), MethodRef("com.example.A", "run")), refs)
    }

    @Test fun flagsSequencedMembersButNotOlderSameNamedOnes() {
        val refs = DexMethodRefs.read(dexWith(
            "Ljava/util/List;" to "removeFirst",
            "Ljava/util/ArrayList;" to "getLast",
            "Ljava/util/LinkedHashMap;" to "firstEntry",
            "Ljava/util/Deque;" to "removeFirst",       // API 9
            "Ljava/util/LinkedList;" to "getFirst",     // API 1
            "Ljava/util/TreeMap;" to "firstEntry",      // API 9
            "Ljava/util/Comparator;" to "reversed",     // API 24
            "Lkotlin/collections/ArrayDeque;" to "removeFirst"
        ))
        assertEquals(
            listOf("java.util.ArrayList.getLast", "java.util.LinkedHashMap.firstEntry", "java.util.List.removeFirst"),
            SequencedApis.violations(refs).map { it.toString() }
        )
    }
}

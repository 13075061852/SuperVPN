package app.supervpn.android.data

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer

/**
 * One JNI call per large snapshot, never per node. The frame only exists in
 * memory. Android still reads/writes the same encrypted v2 JSON file and owns
 * the Keystore key. For older formats and unsupported sizes use the v2 reader.
 */
internal object NativeState {
    internal val available by lazy {
        try {
            System.loadLibrary("supervpn_state")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    private external fun encodeRows(frame: ByteArray): ByteArray?
    private external fun decodeState(json: ByteArray): ByteArray?

    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val MAX_ROWS = 20_000

    private fun DataOutputStream.text(value: String?) {
        if (value == null) {
            writeInt(-1)
            return
        }
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun ByteBuffer.text(): String? {
        val length = int
        if (length == -1) return null
        require(length in 0..remaining())
        val result = String(array(), position(), length, Charsets.UTF_8)
        position(position() + length)
        return result
    }

    private inline fun <T> attempt(block: () -> T?): T? = try {
        if (available) block() else null
    } catch (_: UnsatisfiedLinkError) {
        null
    } catch (_: Exception) {
        null
    }

    fun encode(nodes: List<Node>): String? {
        if (nodes.size !in 32..MAX_ROWS) return null
        return attempt {
            val buffer = ByteArrayOutputStream(nodes.size * 384)
            val out = DataOutputStream(buffer)
            out.writeInt(nodes.size)
            for (n in nodes) {
                out.text(n.id)
                out.text(n.name)
                out.text(n.protocol)
                out.text(n.host)
                out.writeInt(n.port)
                out.text(n.encodedOutbound)
                out.text(n.subscriptionId)
                out.writeBoolean(n.insecureRequested)
                out.writeBoolean(n.favorite)
                out.text(n.originalName)
                out.text(n.rawLink)
                if (buffer.size() > MAX_BYTES) return null
            }
            encodeRows(buffer.toByteArray())?.toString(Charsets.UTF_8)
        }
    }

    fun decode(text: String): Pair<JSONObject, List<Node>>? {
        if (text.length !in 16_384..MAX_BYTES) return null
        return attempt {
            val input = ByteBuffer.wrap(decodeState(text.toByteArray(Charsets.UTF_8)) ?: return null)
            val meta = JSONObject(requireNotNull(input.text()))
            val count = input.int
            require(count in 0..MAX_ROWS)
            val nodes = List(count) {
                Node(
                    id = requireNotNull(input.text()),
                    name = requireNotNull(input.text()),
                    protocol = requireNotNull(input.text()),
                    host = requireNotNull(input.text()),
                    port = input.int,
                    outbound = JSONObject(requireNotNull(input.text())),
                    subscriptionId = input.text()?.takeIf(String::isNotEmpty),
                    insecureRequested = input.get().toInt() != 0,
                    favorite = input.get().toInt() != 0,
                    originalName = input.text()?.takeIf(String::isNotBlank),
                    rawLink = input.text()?.takeIf(String::isNotEmpty),
                )
            }
            require(!input.hasRemaining())
            meta to nodes
        }
    }
}

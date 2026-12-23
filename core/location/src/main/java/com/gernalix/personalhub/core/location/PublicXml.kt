package com.gernalix.personalhub.core.location

import java.io.InputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** The two feeds are UTF-8 documents with a known root and no DTD. Reject other prologs
 * before handing data to the platform parser, including on Android versions without SAX features. */
internal abstract class PublicXml : DefaultHandler() {
    final override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
        throw SAXException("External XML entities disabled")

    fun parse(input: InputStream, root: String) {
        val stream = input.buffered(64 * 1024)
        val prefix = ByteArray(2048)
        stream.mark(prefix.size + 1)
        var count = 0
        while (count < prefix.size) {
            val read = stream.read(prefix, count, prefix.size - count)
            if (read < 0) break
            count += read
        }
        stream.reset()
        val header = String(prefix, 0, count, Charsets.UTF_8).removePrefix("\uFEFF")
        require(Regex("^\\s*(?:<\\?xml[^<>]*\\?>\\s*)?<$root(?:\\s|>)").containsMatchIn(header))
        val parser = SAXParserFactory.newInstance().newSAXParser()
        parser.parse(InputSource(stream).apply { encoding = "UTF-8" }, this)
    }
}

/** Also bound expanded data, even when the response has no Content-Length. */
class BoundedInputStream(input: InputStream, private val limit: Long, private val checkActive: () -> Unit = {}) :
    java.io.FilterInputStream(input) {
    private var count = 0L
    override fun read(): Int {
        checkActive()
        val next = super.read()
        if (next >= 0) require(++count <= limit)
        return next
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        checkActive()
        val n = super.read(b, off, len)
        if (n > 0) {
            count += n
            require(count <= limit)
        }
        return n
    }
}

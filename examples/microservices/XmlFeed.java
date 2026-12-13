/*
 * XmlFeed.java
 * Passes body chunks to the Gonzalez push parser.
 */

import java.nio.ByteBuffer;

import org.bluezoo.gonzalez.Parser;
import org.xml.sax.SAXException;

/**
 * Passes body chunks to a {@link Parser}. The parser may leave the first
 * bytes of a character that straddles the end of a chunk unconsumed, and
 * expects them back at the head of the next buffer. Only those few bytes
 * are kept: a chunk is otherwise parsed where it is, without copying.
 */
final class XmlFeed {

    private final Parser parser;
    private ByteBuffer held;

    XmlFeed(Parser parser) {
        this.parser = parser;
    }

    void receive(ByteBuffer data) throws SAXException {
        ByteBuffer input = data;
        if (held != null) {
            input = ByteBuffer.allocate(held.remaining() + data.remaining());
            input.put(held).put(data).flip();
            held = null;
        }
        parser.receive(input);
        if (input.hasRemaining()) {
            held = ByteBuffer.allocate(input.remaining());
            held.put(input).flip();
        }
    }

}

/*
 * XmlEchoService.java
 * A microservice that echoes the text of an XML request, writing its answer
 * while the request is still arriving.
 */

import java.io.IOException;
import java.nio.ByteBuffer;

import org.bluezoo.gonzalez.Parser;
import org.bluezoo.gonzalez.XMLWriter;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.http.HttpMethod;
import org.bluezoo.gumdrop.http.HttpServer;
import org.bluezoo.gumdrop.http.server.DefaultHttpRequestHandler;
import org.bluezoo.gumdrop.http.server.HttpRequestHandler;
import org.bluezoo.gumdrop.http.server.HttpResponse;
import org.bluezoo.gumdrop.http.server.HttpStreamHandler;
import org.bluezoo.gumdrop.mime.ContentType;
import org.bluezoo.gumdrop.util.AbstractXMLHandler;
import org.bluezoo.gumdrop.util.XMLParseUtils;
import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.SAXNotSupportedException;

import static java.nio.charset.StandardCharsets.UTF_8;

@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public final class XmlEchoService {

    /**
     * Handles POST /echo. Both sides stream: each chunk of the request is
     * parsed as it arrives and what it holds is written to the response, so
     * a request of any size is served in the same memory.
     */
    static final class XmlEchoHandler extends DefaultHttpRequestHandler {

        private final Parser parser = new Parser();
        private final XmlFeed feed = new XmlFeed(parser);
        private final HttpResponse response;
        private HttpMethod method;
        private String path;
        private ContentType contentType;
        private BodyChannel body;
        private XMLWriter xml;
        private boolean accepted;
        private boolean paused;

        XmlEchoHandler(HttpResponse response) {
            this.response = response;
        }

        @Override
        public void method(HttpMethod method) {
            this.method = method;
        }

        @Override
        public void target(ByteBuffer target) {
            // a read-only view that is only valid during this call
            path = UTF_8.decode(target).toString();
        }

        @Override
        public void contentType(ContentType contentType) {
            this.contentType = contentType;
        }

        @Override
        public void endHeaders() {
            if (!"/echo".equals(path)) {
                sendError(404, "Not Found");
                return;
            }
            if (method != HttpMethod.POST) {
                sendError(405, "Method Not Allowed");
                return;
            }
            if (contentType == null || !contentType.isMimeType("application/xml")) {
                sendError(415, "Unsupported Media Type");
                return;
            }
            try {
                // Gonzalez's own event interface, not SAX
                parser.setXMLHandler(new EchoXmlHandler());
            } catch (SAXNotSupportedException e) {
                sendError(500, e.getMessage());
                return;
            }
            parser.setEntityResolver(XMLParseUtils.DENY_EXTERNAL_ENTITIES);
            accepted = true;
        }

        @Override
        public void bodyContent(ByteBuffer data) {
            if (!accepted) {
                return;
            }
            try {
                feed.receive(data);
            } catch (SAXException e) {
                fail(e);
                return;
            }
            // Take no more of the request while the answer is backed up
            if (!paused && body != null && body.isBackedUp()) {
                paused = true;
                response.pauseRequestBody();
                body.whenDrained(new Runnable() {
                    @Override
                    public void run() {
                        resume();
                    }
                });
            }
        }

        private void resume() {
            if (paused) {
                paused = false;
                response.resumeRequestBody();
            }
        }

        @Override
        public void endMessage() {
            if (!accepted) {
                return;
            }
            try {
                parser.close();
                xml.close();
                body.whenDrained(new Runnable() {
                    @Override
                    public void run() {
                        resume();
                        response.endMessage();
                    }
                });
            } catch (SAXException e) {
                fail(e);
            } catch (IOException e) {
                response.cancel();
            }
        }

        private void fail(SAXException e) {
            accepted = false;
            if (body == null || !body.hasWritten()) {
                sendError(400, "Invalid XML: " + e.getMessage());
            } else {
                // the answer has begun: all that is left is to abandon it
                response.cancel();
            }
        }

        private void sendError(int code, String message) {
            response.status(code);
            response.contentType(new ContentType("text", "plain", null));
            response.bodyContent(ByteBuffer.wrap(message.getBytes(UTF_8)));
            response.endMessage();
        }

        /**
         * Writes the answer as the request is parsed: an element named as
         * the request's root element, holding the request's text.
         */
        private final class EchoXmlHandler extends AbstractXMLHandler {
            private int depth;

            @Override
            protected void startElement(String uri, String localName, String qName,
                                        Attributes atts) throws SAXException {
                if (depth++ > 0) {
                    return;
                }
                body = new BodyChannel(response,
                        new ContentType("application", "xml", null));
                xml = new XMLWriter(body, 8192);
                try {
                    xml.writeStartElement(localName);
                    xml.writeDefaultNamespace("urn:example:echo");
                } catch (IOException e) {
                    throw new SAXException(e);
                }
            }

            @Override
            protected void characters(char[] ch, int start, int length) throws SAXException {
                try {
                    xml.writeCharacters(ch, start, length);
                } catch (IOException e) {
                    throw new SAXException(e);
                }
            }

            @Override
            protected void endElement(String uri, String localName, String qName)
                    throws SAXException {
                if (--depth > 0) {
                    return;
                }
                try {
                    xml.writeEndElement();
                } catch (IOException e) {
                    throw new SAXException(e);
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 9090;

        HttpServer server = HttpServer.compose()
                .plaintextListener(port)
                .streamHandler(new HttpStreamHandler() {
                    @Override
                    public HttpRequestHandler openStream(HttpResponse response) {
                        return new XmlEchoHandler(response);
                    }
                })
                .server();

        Gumdrop gumdrop = Gumdrop.boot();
        gumdrop.addServer(server);
        System.out.println("XML echo service on port " + port);
        gumdrop.join();
    }

    private XmlEchoService() {
    }

}

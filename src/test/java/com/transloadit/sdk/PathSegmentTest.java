package com.transloadit.sdk;

import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Escape IDs in request paths. Checks the raw request line, as it is received by the server.
 */
public class PathSegmentTest {
    private RequestLineServer server;
    private Transloadit transloadit;

    /**
     * A method that puts an ID in the request path.
     */
    private interface Call {
        void run(String id) throws RequestException, LocalOperationException;
    }

    /**
     * Starts a server that records the request lines without decoding them.
     *
     * @throws IOException if the server can't be started.
     */
    @BeforeEach
    public void setUp() throws IOException {
        server = new RequestLineServer();
        transloadit = new Transloadit("KEY", "SECRET", server.getUrl());
    }

    /**
     * Stops the server.
     *
     * @throws IOException if the server can't be stopped.
     */
    @AfterEach
    public void tearDown() throws IOException {
        server.close();
    }

    private Map<String, Call> calls() {
        Map<String, Call> calls = new LinkedHashMap<String, Call>();
        calls.put("GET /assemblies/", id -> transloadit.getAssembly(id));
        calls.put("GET /templates/", id -> transloadit.getTemplate(id));
        calls.put("PUT /templates/", id -> transloadit.updateTemplate(id, new HashMap<String, Object>()));
        calls.put("DELETE /templates/", id -> transloadit.deleteTemplate(id));
        return calls;
    }

    private void assertRequestLine(String expected) {
        Assertions.assertEquals(1, server.requestLines.size(), expected);
        // GET requests carry their params in the query string
        Assertions.assertEquals(expected + " HTTP/1.1",
                server.requestLines.get(0).replaceFirst("\\?(params|signature)=\\S*", ""));
    }

    private void assertSegment(String id, String segment) throws RequestException, LocalOperationException {
        server.requestLines.clear();
        transloadit.getAssembly(id);
        assertRequestLine("GET /assemblies/" + segment);
        assertTemplateSegment(id, segment);
    }

    private void assertTemplateSegment(String id, String segment) throws RequestException, LocalOperationException {
        Map<String, Call> calls = calls();
        calls.remove("GET /assemblies/");
        for (Map.Entry<String, Call> call : calls.entrySet()) {
            server.requestLines.clear();
            call.getValue().run(id);
            assertRequestLine(call.getKey() + segment);
        }
    }

    /**
     * Checks that any ID is sent as exactly one path segment, which is encoded once.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     */
    @Test
    public void escapesIds() throws RequestException, LocalOperationException {
        assertSegment("a/../b?c=d#e%2f", "a%2F..%2Fb%3Fc=d%23e%252f");
        assertSegment("a b+c\\d", "a%20b+c%5Cd");
        assertSegment(" \u00e9\ud83d\ude00\r\n\t\u0000\u007f", "%20%C3%A9%F0%9F%98%80%0D%0A%09%00%7F");
        assertSegment("\"<>[]^`{|}", "%22%3C%3E%5B%5D%5E%60%7B%7C%7D");
        assertSegment("%2e%2e%2e", "%252e%252e%252e");
        assertSegment("%2f", "%252f");
    }

    /**
     * Checks that normal IDs are sent unchanged.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     */
    @Test
    public void keepsNormalIds() throws RequestException, LocalOperationException {
        assertSegment("76fe5df1c93a0a530f3e583805cf98b4", "76fe5df1c93a0a530f3e583805cf98b4");
        assertSegment("my-template_1.0", "my-template_1.0");
        assertSegment("name@1.0", "name@1.0");
        assertSegment("...", "...");
        String allowed = "azAZ09-._~!$&'()*+,;=:@";
        assertSegment(allowed, allowed);
    }

    /**
     * Checks that Builtin Templates keep the slash of their prefix, and that the rest is one path segment.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     */
    @Test
    public void keepsBuiltinTemplatePrefix() throws RequestException, LocalOperationException {
        for (String id : new String[]{"builtin/encode-hls-video@latest", "builtin/encode-hls-video@0.0.1",
                "builtin/encode-hls-video", "builtin/x@.."}) {
            assertTemplateSegment(id, id);
        }
        assertTemplateSegment("builtin/../bill", "builtin/..%2Fbill");
        assertTemplateSegment("builtin/x/../../bill", "builtin/x%2F..%2F..%2Fbill");
        assertTemplateSegment("builtin/x@1/../../bill", "builtin/x@1%2F..%2F..%2Fbill");
        assertTemplateSegment("builtin//x", "builtin/%2Fx");
        assertTemplateSegment("builtin/x?a#b%2f\\\n", "builtin/x%3Fa%23b%252f%5C%0A");
        for (String id : new String[]{"builtin", "/builtin/x", "Builtin/x", "other/x", "../builtin/x"}) {
            assertTemplateSegment(id, id.replace("/", "%2F"));
        }

        server.requestLines.clear();
        transloadit.getAssembly("builtin/x@latest");
        assertRequestLine("GET /assemblies/builtin%2Fx@latest");
    }

    /**
     * Checks that a Builtin Template without a valid name is rejected before a request is sent.
     */
    @Test
    public void rejectsInvalidBuiltinTemplates() {
        for (String id : new String[]{"builtin/", "builtin/.", "builtin/..", "builtin/%2e%2E", "builtin/.%2e"}) {
            Map<String, Call> calls = calls();
            calls.remove("GET /assemblies/");
            for (Map.Entry<String, Call> call : calls.entrySet()) {
                Assertions.assertThrows(LocalOperationException.class, () -> call.getValue().run(id),
                        call.getKey() + id);
            }
        }
        Assertions.assertEquals(Collections.emptyList(), server.requestLines);
    }

    /**
     * Checks that the month and year of a bill are sent as one path segment.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     */
    @Test
    public void sendsBillMonthAsOneSegment() throws RequestException, LocalOperationException {
        transloadit.getBill(9, 2016);
        assertRequestLine("GET /bill/2016-09");
    }

    /**
     * Checks that IDs which can't be expressed as a path segment are rejected before a request is sent.
     */
    @Test
    public void rejectsInvalidIds() {
        for (String id : new String[]{"", null, ".", "..", "%2e", "%2E", ".%2e", "%2E.", "%2e%2E"}) {
            for (Map.Entry<String, Call> call : calls().entrySet()) {
                Assertions.assertThrows(LocalOperationException.class, () -> call.getValue().run(id),
                        call.getKey() + id);
            }
        }
        Assertions.assertEquals(Collections.emptyList(), server.requestLines);
    }
}

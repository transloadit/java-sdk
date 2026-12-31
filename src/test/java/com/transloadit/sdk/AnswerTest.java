package com.transloadit.sdk;

import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.AssemblyResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.Mockito;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Checks what happens if the API answers without the status of an Assembly.
 */
public class AnswerTest {
    private static final String PATH = "/assemblies/76fe5df1c93a0a530f3e583805cf98b4";
    private static final String HTML = "<html>Bad gateway</html>";

    private RequestLineServer server;
    private Transloadit transloadit;

    /**
     * Starts the server.
     *
     * @throws IOException if it can't be started.
     */
    @BeforeEach
    public void setUp() throws IOException {
        server = new RequestLineServer();
        transloadit = new Transloadit("KEY", "SECRET", server.getUrl());
    }

    /**
     * Stops the server.
     *
     * @throws IOException if it can't be stopped.
     */
    @AfterEach
    public void tearDown() throws IOException {
        server.close();
    }

    private Assembly newAssembly() {
        Assembly assembly = transloadit.newAssembly();
        assembly.addFile(new File("LICENSE"), "file_name");
        return assembly;
    }

    private Assembly newWaitingAssembly() {
        Assembly assembly = newAssembly();
        assembly.setShouldWaitForCompletion(true);
        return assembly;
    }

    private Assembly newListeningAssembly() {
        Assembly assembly = newAssembly();
        assembly.setAssemblyListener(Mockito.mock(AssemblyListener.class));
        return assembly;
    }

    private Map<String, Executable> calls() {
        Map<String, Executable> calls = new LinkedHashMap<String, Executable>();
        calls.put("save with tus", () -> newAssembly().save(true));
        calls.put("save without tus", () -> newAssembly().save(false));
        calls.put("save with tus, waiting", () -> newWaitingAssembly().save(true));
        calls.put("save without tus, waiting", () -> newWaitingAssembly().save(false));
        calls.put("save with tus, listening", () -> newListeningAssembly().save(true));
        calls.put("save without tus, listening", () -> newListeningAssembly().save(false));
        calls.put("getAssembly", () -> transloadit.getAssembly(PATH.substring("/assemblies/".length())));
        calls.put("getAssemblyByUrl", () -> transloadit.getAssemblyByUrl(server.getUrl() + PATH));
        calls.put("cancelAssembly", () -> transloadit.cancelAssembly(server.getUrl() + PATH));
        return calls;
    }

    private void assertMissingAssembly(String name, Executable call, int status) {
        RequestException error = Assertions.assertThrows(RequestException.class, call, name);
        Assertions.assertEquals("The API answered with HTTP status " + status
                + ", but without the expected details of an Assembly.", error.getMessage(), name);
    }

    /**
     * Checks that answers without an Assembly lead to an exception of the SDK.
     */
    @Test
    public void refusesAnswersWithoutAssembly() {
        for (String status : new String[]{"200 OK", "502 Bad Gateway"}) {
            for (String body : new String[]{HTML, "", "[]", "null", "{\"ok\":", "{}", "{\"items\":[]}",
                    "{\"ok\":null}", "{\"ok\":false}", "{\"error\":{\"code\":1}}",
                    "{\"ok\":\"\"}", "{\"error\":\" \"}", "{\"assembly_id\":\"id\"}",
                    "{\"ok\":false,\"assembly_id\":\"id\"}"}) {
                server.respondWith(status, "", body);
                for (Map.Entry<String, Executable> call : calls().entrySet()) {
                    assertMissingAssembly(call.getKey() + ": " + status + " " + body, call.getValue(),
                            Integer.parseInt(status.substring(0, 3)));
                }
            }
        }
    }

    /**
     * Checks answers which contain a status, but not the addresses needed to go on.
     */
    @Test
    public void refusesIncompleteAssembly() {
        server.respondWith("200 OK", "", "{\"ok\":\"ASSEMBLY_EXECUTING\",\"assembly_id\":\"id\"}");
        assertMissingAssembly("tus", () -> newAssembly().save(true), 200);
        assertMissingAssembly("waiting", () -> newWaitingAssembly().save(false), 200);
        assertMissingAssembly("listening with tus", () -> newListeningAssembly().save(true), 200);
        assertMissingAssembly("listening without tus", () -> newListeningAssembly().save(false), 200);
        server.respondWith("200 OK", "", "{\"error\":{\"code\":1},\"assembly_id\":\"id\"}");
        assertMissingAssembly("error is not a text", () -> newAssembly().save(true), 200);
    }

    /**
     * Checks that waiting ends with an exception of the SDK, if a later answer contains no Assembly.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if the Assembly can't be created.
     */
    @Test
    public void refusesLaterAnswerWithoutAssembly() throws RequestException, LocalOperationException {
        for (String body : new String[]{HTML, "{}"}) {
            server.respondWith("200 OK", "", "{\"ok\":\"ASSEMBLY_EXECUTING\",\"assembly_ssl_url\":\""
                    + server.getUrl() + PATH + "\"}");
            AssemblyResponse response = newAssembly().save(false);
            server.respondWith("502 Bad Gateway", "", body);
            assertMissingAssembly(body, () -> newAssembly().waitTillComplete(response), 502);
        }
    }

    /**
     * Checks that errors of the API are still returned, or thrown with their code if files are uploaded with tus.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     */
    @Test
    public void keepsErrorsOfTheApi() throws RequestException, LocalOperationException {
        server.respondWith("400 Bad Request", "", "{\"error\":\"INVALID_FORM_DATA\",\"message\":\"text\"}");
        for (AssemblyResponse response : new AssemblyResponse[]{newAssembly().save(false),
                newWaitingAssembly().save(false), newListeningAssembly().save(false),
                transloadit.getAssemblyByUrl(server.getUrl() + PATH),
                transloadit.cancelAssembly(server.getUrl() + PATH)}) {
            Assertions.assertEquals(400, response.status());
            Assertions.assertEquals("INVALID_FORM_DATA", response.json().getString("error"));
        }
        RequestException error = Assertions.assertThrows(RequestException.class, () -> newAssembly().save(true));
        Assertions.assertEquals("Request to Assembly failed: INVALID_FORM_DATA", error.getMessage());
    }
}

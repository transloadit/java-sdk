package com.transloadit.sdk;

import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.AssemblyResponse;
import com.transloadit.sdk.response.Response;
import io.tus.java.client.ProtocolException;
import io.tus.java.client.TusUpload;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks that requests do not follow redirects to another host.
 */
public class RedirectTest {
    private static final String ID = "76fe5df1c93a0a530f3e583805cf98b4";
    private static final String[] REDIRECTS = {"301 Moved Permanently", "302 Found", "303 See Other",
            "307 Temporary Redirect", "308 Permanent Redirect"};

    private final ProxySelector defaultProxySelector = ProxySelector.getDefault();
    private final String strictPostRedirect = System.getProperty("http.strictPostRedirect");
    private RequestLineServer server;
    private RequestLineServer otherServer;
    private Transloadit transloadit;

    /**
     * Starts the API server, and another server that must not receive requests.
     *
     * @throws IOException if a server can't be started.
     */
    @BeforeEach
    public void setUp() throws IOException {
        server = new RequestLineServer();
        otherServer = new RequestLineServer();
        // An upload would continue at the address in this answer.
        otherServer.respondWith("201 Created", "Location: " + otherServer.getUrl() + "/files/1\r\n",
                "{\"ok\":\"ASSEMBLY_UPLOADING\",\"assembly_ssl_url\":\"" + otherServer.getUrl() + "/assemblies/" + ID
                        + "\",\"tus_url\":\"" + otherServer.getUrl() + "/files\"}");
        transloadit = new Transloadit("KEY", "SECRET", server.getUrl());
    }

    /**
     * Stops the servers and restores the settings.
     *
     * @throws IOException if a server can't be stopped.
     */
    @AfterEach
    public void tearDown() throws IOException {
        ProxySelector.setDefault(defaultProxySelector);
        if (strictPostRedirect == null) {
            System.clearProperty("http.strictPostRedirect");
        } else {
            System.setProperty("http.strictPostRedirect", strictPostRedirect);
        }
        server.close();
        otherServer.close();
    }

    private Assembly newAssembly() {
        Assembly assembly = transloadit.newAssembly();
        assembly.addFile(new File("LICENSE"), "file_name");
        return assembly;
    }

    private Map<String, Executable> calls() {
        Map<String, Executable> calls = new LinkedHashMap<String, Executable>();
        calls.put("getAssembly", () -> transloadit.getAssembly(ID));
        calls.put("getAssemblyByUrl", () -> transloadit.getAssemblyByUrl(server.getUrl() + "/assemblies/" + ID));
        calls.put("cancelAssembly", () -> transloadit.cancelAssembly(server.getUrl() + "/assemblies/" + ID));
        calls.put("listAssemblies", () -> transloadit.listAssemblies());
        calls.put("getTemplate", () -> transloadit.getTemplate(ID));
        calls.put("updateTemplate", () -> transloadit.updateTemplate(ID, new HashMap<String, Object>()));
        calls.put("deleteTemplate", () -> transloadit.deleteTemplate(ID));
        calls.put("listTemplates", () -> transloadit.listTemplates());
        calls.put("getBill", () -> transloadit.getBill(1, 2026));
        calls.put("Template.save", () -> transloadit.newTemplate("name").save());
        calls.put("Assembly.save without tus", () -> newAssembly().save(false));
        calls.put("Assembly.save with tus", () -> newAssembly().save(true));
        return calls;
    }

    /**
     * Checks that no call sends anything to another host, and that the error does not contain its address.
     */
    @Test
    public void noCallFollowsRedirectsToOtherHosts() {
        // The API may have done its work before it redirects, so the request must not be sent again either.
        transloadit.setQualifiedErrorsForRetry(new ArrayList<String>(Collections.singletonList("java.io.IOException")));
        transloadit.setRetryAttemptsRequestException(1);
        for (String status : REDIRECTS) {
            for (Map.Entry<String, Executable> call : calls().entrySet()) {
                String name = call.getKey() + " with " + status;
                server.requestLines.clear();
                server.respondWith(status, "Location: " + otherServer.getUrl() + "/secret\r\n", "{}");
                Throwable error = null;
                try {
                    call.getValue().execute();
                } catch (Throwable e) {
                    error = e;
                }
                Assertions.assertEquals(0, otherServer.connections.get(), name);
                Assertions.assertEquals(1, server.requestLines.size(), name);
                Assertions.assertInstanceOf(RequestException.class, error, name);
                Assertions.assertEquals("java.io.IOException: Refused to follow a redirect to another host.",
                        error.getMessage(), name);
                Assertions.assertNull(error.getCause().getCause(), name);
            }
        }
    }

    /**
     * Checks that a redirect to an address that is not HTTP is an error too, and not an answer of the API.
     */
    @Test
    public void refusesRedirectsWithoutHttpAddress() {
        for (String location : new String[] {"ftp://other.example/secret", "http://"}) {
            server.respondWith("302 Found", "Location: " + location + "\r\n", "{}");
            RequestException error = Assertions.assertThrows(RequestException.class,
                    () -> transloadit.listTemplates(), location);
            Assertions.assertEquals("java.io.IOException: Refused to follow a redirect to another host.",
                    error.getMessage(), location);
        }
    }

    /**
     * Checks that a proxy of the system is still used, and that redirects are handled the same way there.
     *
     * @throws Exception if a request fails.
     */
    @Test
    public void usesProxyOfTheSystem() throws Exception {
        ProxySelector.setDefault(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                return Collections.singletonList(
                        new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", server.getPort())));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException e) {
                // the request fails
            }
        });
        Transloadit client = new Transloadit("KEY", "SECRET", "http://api.example");
        Response response = client.getTemplate(ID);
        Assertions.assertEquals(200, response.status());
        Assertions.assertTrue(server.requestLines.get(0).startsWith("GET http://api.example/templates/" + ID));

        server.requestLines.clear();
        server.respondWith("307 Temporary Redirect", "Location: http://other.example/\r\n", "");
        Assertions.assertThrows(RequestException.class, () -> client.getTemplate(ID));
        Assertions.assertEquals(1, server.requestLines.size());

        // OkHttp gives up after 20 redirects.
        server.requestLines.clear();
        server.respondWith("307 Temporary Redirect", "Location: /templates\r\n", "");
        Assertions.assertThrows(RequestException.class, () -> client.getTemplate(ID));
        Assertions.assertEquals("GET http://api.example/templates HTTP/1.1", server.requestLines.get(1));
    }

    /**
     * Checks that an upload is not created on another host, even if the JVM is set up to follow such redirects.
     *
     * @throws Exception if the file can't be opened.
     */
    @Test
    public void uploadsDoNotFollowRedirects() throws Exception {
        System.setProperty("http.strictPostRedirect", "true");
        server.respondWith("307 Temporary Redirect", "Location: " + otherServer.getUrl() + "/files\r\n", "");
        Assembly assembly = newAssembly();
        assembly.tusClient.setUploadCreationURL(new URL(server.getUrl() + "/files"));
        Assertions.assertThrows(ProtocolException.class,
                () -> assembly.tusClient.createUpload(new TusUpload(new File("LICENSE"))));
        Assertions.assertEquals(Collections.singletonList("POST /files HTTP/1.1"), server.requestLines);
        Assertions.assertEquals(0, otherServer.connections.get());
    }

    /**
     * Checks that an Assembly can be created if its Template contains a redirect_url, which is not requested.
     *
     * @throws Exception if the Assembly can't be created.
     */
    @Test
    public void createsAssemblyWithRedirectUrl() throws Exception {
        try (LocalTusServer api = new LocalTusServer()) {
            api.redirectUrl = otherServer.getUrl() + "/thanks";
            transloadit = new Transloadit("KEY", "SECRET", api.getUrl());
            for (boolean isResumable : new boolean[]{false, true}) {
                for (boolean hasId : new boolean[]{false, true}) {
                    Assembly assembly = newAssembly();
                    if (!hasId) {
                        assembly.wipeAssemblyID();
                    }
                    AssemblyResponse response = assembly.save(isResumable);
                    Assertions.assertEquals(200, response.status());
                    Assertions.assertEquals(api.getUrl() + "/assemblies" + (hasId ? "/" + assembly.assemblyId : ""),
                            response.getSslUrl());
                }
            }
        }
        Assertions.assertEquals(0, otherServer.connections.get());
    }
}

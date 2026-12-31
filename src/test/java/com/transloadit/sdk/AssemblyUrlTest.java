package com.transloadit.sdk;

import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.AssemblyResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Check Assembly URLs. Checks the raw request line, as it is received by the server.
 */
public class AssemblyUrlTest {
    private static final String PATH = "/assemblies/76fe5df1c93a0a530f3e583805cf98b4";

    private final ProxySelector defaultProxySelector = ProxySelector.getDefault();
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
        transloadit = new Transloadit("KEY", "SECRET", server.getUrl());
    }

    /**
     * Stops the servers and restores the proxy settings.
     *
     * @throws IOException if a server can't be stopped.
     */
    @AfterEach
    public void tearDown() throws IOException {
        ProxySelector.setDefault(defaultProxySelector);
        server.close();
        otherServer.close();
    }

    /**
     * Sends all requests to the local server, so that requests to any host are recorded and none leave the machine.
     */
    private void recordAllHosts() {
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
    }

    private void assertRefused(Transloadit client, String url) {
        Assertions.assertThrows(LocalOperationException.class, () -> client.getAssemblyByUrl(url), "GET " + url);
        Assertions.assertThrows(LocalOperationException.class, () -> client.cancelAssembly(url), "DELETE " + url);
        Assertions.assertEquals(Collections.emptyList(), server.requestLines, url);
    }

    /**
     * Checks that URLs of the configured endpoint are requested unchanged.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     */
    @Test
    public void acceptsConfiguredEndpoint() throws RequestException, LocalOperationException {
        for (String hostUrl : new String[]{server.getUrl(), server.getUrl() + "/", server.getUrl() + "//"}) {
            server.requestLines.clear();
            Transloadit client = new Transloadit("KEY", "SECRET", hostUrl);
            client.getAssemblyByUrl(server.getUrl() + PATH);
            client.cancelAssembly(server.getUrl() + PATH);
            Assertions.assertEquals(2, server.requestLines.size());
            Assertions.assertTrue(server.requestLines.get(0).startsWith("GET " + PATH + "?"));
            Assertions.assertEquals("DELETE " + PATH + " HTTP/1.1", server.requestLines.get(1));

            server.requestLines.clear();
            assertRefused(client, server.getUrl() + "/" + PATH);
            assertRefused(client, server.getUrl() + "//" + PATH);
        }
    }

    /**
     * Checks that an overridden {@link Transloadit#getHostUrl()} is used, like it is for other requests.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     */
    @Test
    public void usesOverriddenHostUrl() throws RequestException, LocalOperationException {
        Transloadit client = new Transloadit("KEY", "SECRET", "http://example.com") {
            @Override
            public String getHostUrl() {
                return server.getUrl();
            }
        };
        assertRefused(client, "http://example.com" + PATH);
        client.cancelAssembly(server.getUrl() + PATH);
        Assertions.assertEquals(Collections.singletonList("DELETE " + PATH + " HTTP/1.1"), server.requestLines);
    }

    /**
     * Checks that a configured base path is accepted next to the origin alone, but no other base path.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     */
    @Test
    public void acceptsConfiguredBasePath() throws RequestException, LocalOperationException {
        for (String basePath : new String[]{"/api", "/api/", "/api//", "/api/v1.0"}) {
            Transloadit client = new Transloadit("KEY", "SECRET", server.getUrl() + basePath);
            for (String path : new String[]{basePath.replaceFirst("/+$", "") + PATH, PATH}) {
                server.requestLines.clear();
                client.getAssemblyByUrl(server.getUrl() + path);
                client.cancelAssembly(server.getUrl() + path);
                Assertions.assertEquals(2, server.requestLines.size());
                Assertions.assertTrue(server.requestLines.get(0).startsWith("GET " + path + "?"));
                Assertions.assertEquals("DELETE " + path + " HTTP/1.1", server.requestLines.get(1));
            }
        }

        server.requestLines.clear();
        Transloadit client = new Transloadit("KEY", "SECRET", server.getUrl() + "/api/v1.0");
        for (String path : new String[]{"/other", "/api", "/api/v1.0/", "/api/v1.0/x", "/api/v1x0", "/api/v1.0/..",
                "/API/v1.0", "/api/v1.0?a=b", "/api/v1.0#a", "//api/v1.0", "/x/api/v1.0", "/api%2Fv1.0"}) {
            assertRefused(client, server.getUrl() + path + PATH);
        }
        for (String suffix : new String[]{"/", "?a=b", "#a", "\n", "0"}) {
            assertRefused(client, server.getUrl() + "/api/v1.0" + PATH + suffix);
        }
        assertRefused(client, otherServer.getUrl() + "/api/v1.0" + PATH);
        assertRefused(client, "https://api2.transloadit.com/api/v1.0" + PATH);
        assertRefused(transloadit, server.getUrl() + "/api" + PATH);
    }

    /**
     * Checks that URLs of the Transloadit API are accepted and always requested over HTTPS.
     *
     * @throws LocalOperationException if the URL is refused.
     */
    @Test
    public void acceptsTransloaditHostsOverHttps() throws LocalOperationException {
        recordAllHosts();
        server.respondWith("403 Forbidden", "", "");  // the proxy refuses to connect
        String longestName = String.join("", Collections.nCopies(58, "a"));
        for (String[] hosts : new String[][]{
                {"api2.transloadit.com", "api2.transloadit.com"},
                {"api2-genet.transloadit.com", "api2-genet.transloadit.com"},
                // the certificate doesn't cover this form
                {"api2.genet.transloadit.com", "api2-genet.transloadit.com"},
                {"api2.eu-west-1.transloadit.com", "api2-eu-west-1.transloadit.com"},
                {"api2." + longestName + ".transloadit.com", "api2-" + longestName + ".transloadit.com"}}) {
            String host = hosts[1];
            for (String scheme : new String[]{"http://", "https://"}) {
                String url = scheme + hosts[0] + PATH;
                Assertions.assertEquals("https://" + host + PATH, transloadit.checkAssemblyUrl(url));
                server.requestLines.clear();
                Assertions.assertThrows(RequestException.class, () -> transloadit.getAssemblyByUrl(url));
                Assertions.assertThrows(RequestException.class, () -> transloadit.cancelAssembly(url));
                String connect = "CONNECT " + host + ":443 HTTP/1.1";
                Assertions.assertEquals(Arrays.asList(connect, connect), server.requestLines);
            }
        }
    }

    /**
     * Checks that anything else than an Assembly URL is refused before a request is sent.
     */
    @Test
    public void refusesOtherUrls() {
        recordAllHosts();
        String api = "https://api2.transloadit.com";
        String id = "76fe5df1c93a0a530f3e583805cf98b4";
        for (String url : new String[]{
                null, "", id, PATH, "/" + PATH, ".example.com" + PATH, "@example.com" + PATH,
                "https://example.com" + PATH, "https://transloadit.com" + PATH,
                "https://api2.transloadit.com.example.com" + PATH, "https://api2xtransloadit.com" + PATH,
                "https://xapi2.transloadit.com" + PATH, "https://api2-.a.b.transloadit.com" + PATH,
                "https://api2.a.b.transloadit.com" + PATH, "https://api2-.transloadit.com.example.com" + PATH,
                "https://api2..transloadit.com" + PATH, "https://api2-a_b.transloadit.com" + PATH,
                "https://user@api2.transloadit.com" + PATH, "https://user:pw@api2.transloadit.com" + PATH,
                "https://api2.transloadit.com@example.com" + PATH, "https://example.com\\@api2.transloadit.com" + PATH,
                "https://api2.transloadit.com:443" + PATH, "https://api2.transloadit.com:8443" + PATH,
                "ftp://api2.transloadit.com" + PATH, "HTTPS://api2.transloadit.com" + PATH,
                api + PATH + "?a=b", api + PATH + "?", api + PATH + "#a", api + PATH + "/", api + PATH + "/a",
                api + PATH + "\n", api + PATH + "\r\n", api + PATH + " ", " " + api + PATH, "\n" + api + PATH,
                api + PATH + "\nx", api + PATH + "0", api + "/assemblies/" + id.substring(1),
                api + "/assemblies/" + id.toUpperCase(Locale.ROOT), api + "/assemblies/../templates/" + id,
                api + "/assemblies", api + "/templates/" + id, api + "//assemblies/" + id,
                server.getUrl() + PATH + "/", server.getUrl() + PATH + "\n", server.getUrl() + "0" + PATH,
                server.getUrl().replace("http:", "https:") + PATH, server.getUrl().replace("127.", "user@127.") + PATH,
                server.getUrl().replace("127.0.0.1", "localhost") + PATH, "http://127.0.0.1" + PATH,
                otherServer.getUrl() + PATH}) {
            assertRefused(transloadit, url);
        }
        // "api2-" and the name are one DNS label, which is limited to 63 characters.
        String name = String.join("", Collections.nCopies(59, "a"));
        for (String separator : new String[]{"-", "."}) {
            assertRefused(transloadit, "https://api2" + separator + name + ".transloadit.com" + PATH);
        }
        // Another endpoint is only accepted when it is the configured one.
        assertRefused(new Transloadit("KEY", "SECRET"), server.getUrl() + PATH);
        // User info in the configured endpoint is not taken for a host.
        assertRefused(new Transloadit("KEY", "SECRET", "http://example.com@127.0.0.1"), "http://example.com" + PATH);
    }

    /**
     * Checks for the reason, as following the redirect could fail with a {@link RequestException} as well.
     */
    private void assertRedirectRefused(Transloadit client, String url) {
        for (Executable call : new Executable[]{() -> client.getAssemblyByUrl(url), () -> client.cancelAssembly(url)}) {
            RequestException e = Assertions.assertThrows(RequestException.class, call);
            Assertions.assertEquals("Refused to follow a redirect to another host.", e.getCause().getMessage());
        }
    }

    /**
     * Checks that a redirect from HTTPS to HTTP is refused, even if the host and port stay the same.
     *
     * @param directory for the certificate of the server.
     * @throws Exception if the server can't be started.
     */
    @Test
    public void doesNotFollowRedirectsFromHttpsToHttp(@TempDir File directory) throws Exception {
        String password = "password";
        File keyStoreFile = new File(directory, "test.p12");
        Process keytool = new ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair",
                "-alias", "test", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=127.0.0.1",
                "-ext", "san=ip:127.0.0.1", "-storetype", "PKCS12", "-keystore", keyStoreFile.getPath(),
                "-storepass", password, "-keypass", password).inheritIO().start();
        Assertions.assertEquals(0, keytool.waitFor());

        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(keyStoreFile)) {
            keyStore.load(in, password.toCharArray());
        }
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keyStore, password.toCharArray());
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null, null);
        trustStore.setCertificateEntry("test", keyStore.getCertificate("test"));
        File trustStoreFile = new File(directory, "trust.p12");
        try (OutputStream out = new FileOutputStream(trustStoreFile)) {
            trustStore.store(out, password.toCharArray());
        }
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), null, null);

        Map<String, String> properties = new HashMap<String, String>();
        properties.put("javax.net.ssl.trustStore", trustStoreFile.getPath());
        properties.put("javax.net.ssl.trustStorePassword", password);
        properties.put("javax.net.ssl.trustStoreType", "PKCS12");
        Map<String, String> previous = new HashMap<String, String>();
        try (RequestLineServer httpsServer = new RequestLineServer("https", context.getServerSocketFactory())) {
            for (Map.Entry<String, String> property : properties.entrySet()) {
                previous.put(property.getKey(), System.setProperty(property.getKey(), property.getValue()));
            }
            httpsServer.respondWith("307 Temporary Redirect",
                    "Location: " + httpsServer.getUrl().replace("https:", "http:") + PATH + "\r\n", "");
            assertRedirectRefused(new Transloadit("KEY", "SECRET", httpsServer.getUrl()), httpsServer.getUrl() + PATH);
            Assertions.assertEquals(2, httpsServer.requestLines.size());
            Assertions.assertEquals(2, httpsServer.connections.get());
        } finally {
            for (Map.Entry<String, String> property : previous.entrySet()) {
                if (property.getValue() == null) {
                    System.clearProperty(property.getKey());
                } else {
                    System.setProperty(property.getKey(), property.getValue());
                }
            }
        }
    }

    /**
     * Checks that redirects are only followed on the same host.
     *
     * @throws LocalOperationException if building the request goes wrong.
     */
    @Test
    public void doesNotFollowRedirectsToOtherHosts() throws LocalOperationException {
        for (String status : new String[]{"301 Moved Permanently", "302 Found", "303 See Other",
                "307 Temporary Redirect", "308 Permanent Redirect"}) {
            server.requestLines.clear();
            server.respondWith(status, "Location: " + otherServer.getUrl() + PATH + "\r\n", "");
            assertRedirectRefused(transloadit, server.getUrl() + PATH);
            Assertions.assertEquals(2, server.requestLines.size(), status);
            Assertions.assertEquals(0, otherServer.connections.get(), status);
        }

        // OkHttp gives up after 20 redirects
        server.requestLines.clear();
        server.respondWith("302 Found", "Location: " + PATH + "\r\n", "");
        Assertions.assertThrows(RequestException.class, () -> transloadit.getAssemblyByUrl(server.getUrl() + PATH));
        Assertions.assertTrue(server.requestLines.size() > 1);
    }

    private Assembly newAssembly() {
        Assembly assembly = new MockTusAssembly(transloadit);  // doesn't upload files
        assembly.addFile(new File("LICENSE"), "file_name");
        server.requestLines.clear();
        server.respondWith("200 OK", "", "{\"ok\":\"ASSEMBLY_EXECUTING\",\"assembly_ssl_url\":\""
                + otherServer.getUrl() + PATH + "\",\"tus_url\":\"" + server.getUrl()
                + "/resumable/files/\",\"update_stream_url\":\"" + otherServer.getUrl() + "/events\"}");
        return assembly;
    }

    /**
     * Checks that an Assembly can be created, if the API returns an Assembly URL that isn't requested.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     */
    @Test
    public void createsAssemblyWithOtherReturnedUrl() throws RequestException, LocalOperationException {
        for (boolean isResumable : new boolean[]{false, true}) {
            AssemblyResponse response = newAssembly().save(isResumable);
            Assertions.assertEquals(otherServer.getUrl() + PATH, response.getSslUrl());
            Assertions.assertEquals(Collections.singletonList("POST /assemblies?redirect=false HTTP/1.1"),
                    server.requestLines);
        }
    }

    /**
     * Checks that a returned Assembly URL is checked before it is polled.
     */
    @Test
    public void checksReturnedUrlBeforePolling() {
        for (boolean isResumable : new boolean[]{false, true}) {
            Assembly assembly = newAssembly();
            assembly.setShouldWaitForCompletion(true);
            Assertions.assertThrows(LocalOperationException.class, () -> assembly.save(isResumable));
            Assertions.assertEquals(Collections.singletonList("POST /assemblies?redirect=false HTTP/1.1"),
                    server.requestLines);
        }
        Assertions.assertEquals(Collections.emptyList(), otherServer.requestLines);
    }

    /**
     * Checks that a returned Assembly URL is checked before it is requested after the last server sent event.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     */
    @Test
    public void checksReturnedUrlAfterServerSentEvents() throws RequestException, LocalOperationException {
        otherServer.respondWith("200 OK", "Content-Type: text/event-stream\r\n", "data: assembly_finished\n\n");
        AssemblyListener listener = Mockito.mock(AssemblyListener.class);
        Assembly assembly = newAssembly();
        assembly.setAssemblyListener(listener);
        assembly.save(false);
        Mockito.verify(listener, Mockito.timeout(10000)).onError(Mockito.any(LocalOperationException.class));
        for (String requestLine : otherServer.requestLines) {
            Assertions.assertEquals("GET /events HTTP/1.1", requestLine);
        }
    }
}

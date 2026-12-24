package com.transloadit.sdk;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;
import org.json.JSONTokener;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Compares the requests the SDK really sends to a loopback server with the public OpenAPI document.
 * See CONTRIBUTING.md for how to run it and how to update the baseline.
 */
class ApiCoverageTest {
    private static final String DOCUMENT_URL = "https://api2.transloadit.com/openapi.json";
    private static final Path BASELINE = Paths.get("src/test/resources/api-coverage-baseline.txt");
    private static final String RESUMABLE = "/resumable/files";
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final int TIMEOUT_SECONDS = 10;

    /** Requests received since the current sample call started, as "METHOD /path". */
    private static final List<String> RECEIVED = Collections.synchronizedList(new ArrayList<>());
    /** Every recorded request with the SDK methods that sent it. */
    private static final Map<String, Set<String>> SENT_BY = new TreeMap<>();
    private static final Map<String, Method> PUBLIC_METHODS = publicMethods();
    /** Public methods that send no request, with the reason. */
    private static final Map<String, String> NO_REQUEST = new TreeMap<>();

    private static HttpServer server;
    private static String host;
    private static long uploadOffset;

    static {
        noRequest("reads or changes client settings",
                "Transloadit.getHostUrl()", "Transloadit.getQualifiedErrorsForRetry()",
                "Transloadit.getRetryAttemptsRateLimit()", "Transloadit.getRetryAttemptsRequestException()",
                "Transloadit.getRetryDelay()", "Transloadit.getSignatureProvider()",
                "Transloadit.setQualifiedErrorsForRetry(ArrayList)", "Transloadit.setRequestSigning(boolean)",
                "Transloadit.setRetryAttemptsRateLimit(int)", "Transloadit.setRetryAttemptsRequestException(int)",
                "Transloadit.setRetryDelay(int)", "Transloadit.setSignatureProvider(SignatureProvider)");
        noRequest("signs a Smart CDN URL locally",
                "Transloadit.getSignedSmartCDNUrl(String, String, String, Map)",
                "Transloadit.getSignedSmartCDNUrl(String, String, String, Map, long)");
        noRequest("creates a builder, its save() sends the request",
                "Transloadit.newAssembly()", "Transloadit.newTemplate(String)");
        noRequest("reads or changes a builder before save()",
                "OptionsBuilder.addField(String, Object)", "OptionsBuilder.addFields(Map)",
                "OptionsBuilder.addOption(String, Object)", "OptionsBuilder.addOptions(Map)",
                "OptionsBuilder.addStep(String, Map)", "OptionsBuilder.addStep(String, String, Map)",
                "OptionsBuilder.getClient()", "OptionsBuilder.removeStep(String)",
                "Template.getName()", "Template.setName(String)",
                "Assembly.addFile(File)", "Assembly.addFile(File, String)",
                "Assembly.addFile(InputStream)", "Assembly.addFile(InputStream, String)",
                "Assembly.getAssemblyListener()", "Assembly.getClientSideGeneratedAssemblyID()",
                "Assembly.getNumberOfFiles()", "Assembly.getRunnableAssemblyListener()",
                "Assembly.getUploadChunkSize()", "Assembly.getUploadSize()", "Assembly.removeFile(String)",
                "Assembly.setAssemblyId(String)", "Assembly.setAssemblyListener(AssemblyListener)",
                "Assembly.setMaxParallelUploads(int)", "Assembly.setShouldWaitForCompletion(boolean)",
                "Assembly.setTusURLStore(TusURLStore)", "Assembly.setUploadChunkSize(int)",
                "Assembly.wipeAssemblyID()");
        noRequest("only stops upload threads", "Assembly.abortUploads()", "Assembly.pauseUploads()");
        noRequest("reads a response that was already received",
                "Response.json()", "Response.status()", "ListResponse.getItems()", "ListResponse.size()",
                "AssemblyResponse.getId()", "AssemblyResponse.getSslUrl()", "AssemblyResponse.getStepResult(String)",
                "AssemblyResponse.getTusUrl()", "AssemblyResponse.getUpdateStreamUrl()", "AssemblyResponse.getUrl()",
                "AssemblyResponse.getWebsocketUrl()", "AssemblyResponse.hasError()", "AssemblyResponse.isAborted()",
                "AssemblyResponse.isCanceled()", "AssemblyResponse.isCompleted()", "AssemblyResponse.isExecuting()",
                "AssemblyResponse.isFinished()", "AssemblyResponse.isUploading()");
    }

    /** One small call per request-sending method. Extra calls cover another path of the same method. */
    private static void runSamples() throws Exception {
        Transloadit client = new Transloadit("KEY", "SECRET", host);
        Map<String, Object> options = new HashMap<>();

        sample(client, "Transloadit.getAssembly(String)", ID);
        sample(client, "Transloadit.getAssemblyByUrl(String)", host + "/assemblies/" + ID);
        sample(client, "Transloadit.cancelAssembly(String)", host + "/assemblies/" + ID);
        sample(client, "Transloadit.listAssemblies()");
        sample(client, "Transloadit.listAssemblies(Map)", options);
        sample(client, "Transloadit.getTemplate(String)", ID);
        sample(client, "Transloadit.updateTemplate(String, Map)", ID, options);
        sample(client, "Transloadit.deleteTemplate(String)", ID);
        sample(client, "Transloadit.listTemplates()");
        sample(client, "Transloadit.listTemplates(Map)", options);
        sample(client, "Transloadit.getBill(int, int)", 7, 2026);
        sample(client.newTemplate("sample"), "Template.save()");

        sample(assemblyWithFile(client), "Assembly.save()");
        sample(assemblyWithFile(client), "Assembly.save(boolean)", false);
        Assembly withoutId = assemblyWithFile(client);
        withoutId.wipeAssemblyID();
        sample(withoutId, "Assembly.save(boolean)", false);
        sample(pausedAssembly(client), "Assembly.resumeUploads()");
    }

    private static Assembly assemblyWithFile(Transloadit client) throws Exception {
        Assembly assembly = client.newAssembly();
        assembly.setAssemblyId(ID);
        assembly.addFile(new ByteArrayInputStream(new byte[2]), "file");
        return assembly;
    }

    // Starts an upload and pauses it after its first byte, because only a paused upload can be resumed.
    private static Assembly pausedAssembly(Transloadit client) throws Exception {
        Assembly assembly = assemblyWithFile(client);
        CountDownLatch paused = new CountDownLatch(1);
        AssemblyListener listener = Mockito.mock(AssemblyListener.class);
        Mockito.doAnswer(call -> {
            assembly.pauseUploads();
            return null;
        }).doNothing().when(listener).onFileUploadProgress(Mockito.anyLong(), Mockito.anyLong());
        Mockito.doAnswer(call -> {
            paused.countDown();
            return null;
        }).when(listener).onFileUploadPaused(Mockito.anyString());
        assembly.setAssemblyListener(listener);
        assembly.setShouldWaitForCompletion(false);
        assembly.setUploadChunkSize(1);
        assembly.save();
        Assertions.assertTrue(paused.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "The sample upload did not pause");
        return assembly;
    }

    // Invokes exactly the named method, so a sample cannot claim coverage for another one.
    private static void sample(Object target, String name, Object... arguments) throws Exception {
        Method method = PUBLIC_METHODS.get(name);
        Assertions.assertNotNull(method, "Sample call for unknown public method " + name);
        RECEIVED.clear();
        // The upload thread needs this lock to leave threadList, which resumeUploads() iterates over.
        synchronized (target) {
            method.invoke(target, arguments);
        }
        if (target instanceof Assembly) {
            awaitUploads((Assembly) target);
        }
        Assertions.assertFalse(RECEIVED.isEmpty(), name + " sent no request to the loopback server");
        RECEIVED.forEach(request -> SENT_BY.computeIfAbsent(request, key -> new TreeSet<>()).add(name));
    }

    private static void awaitUploads(Assembly assembly) throws InterruptedException {
        for (int attempt = 0; attempt < TIMEOUT_SECONDS * 100; attempt++) {
            synchronized (assembly) {
                if (assembly.threadList.isEmpty()) {
                    return;
                }
            }
            Thread.sleep(10);
        }
        Assertions.fail("The sample upload did not finish");
    }

    private static void noRequest(String reason, String... names) {
        Arrays.asList(names).forEach(name -> NO_REQUEST.put(name, reason));
    }

    // Lists the public methods of the client and of all SDK classes reachable through return types.
    private static Map<String, Method> publicMethods() {
        Map<String, Method> methods = new TreeMap<>();
        Set<Class<?>> seen = new HashSet<>();
        Deque<Class<?>> queue = new ArrayDeque<>(Collections.singleton(Transloadit.class));
        while (!queue.isEmpty()) {
            Class<?> type = queue.remove();
            // Interfaces are callbacks that the user of the SDK implements.
            if (!type.getName().startsWith("com.transloadit.sdk.") || type.isInterface() || !seen.add(type)) {
                continue;
            }
            for (Method method : type.getMethods()) {
                if (method.getDeclaringClass() != Object.class && !method.isSynthetic()) {
                    String parameters = Arrays.stream(method.getParameterTypes()).map(Class::getSimpleName)
                            .collect(Collectors.joining(", "));
                    methods.put(method.getDeclaringClass().getSimpleName() + "." + method.getName()
                            + "(" + parameters + ")", method);
                    queue.add(method.getReturnType());
                }
            }
        }
        return methods;
    }

    @BeforeAll
    @Timeout(value = 6 * TIMEOUT_SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    static void recordRequests() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ApiCoverageTest::respond);
        server.start();
        host = "http://127.0.0.1:" + server.getAddress().getPort();
        runSamples();
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    // Records the request and answers like a finished Assembly or a minimal tus server.
    private static void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        // HttpURLConnection cannot send PATCH, so the tus library may use the override header.
        String override = exchange.getRequestHeaders().getFirst("X-HTTP-Method-Override");
        String method = override == null ? exchange.getRequestMethod() : override;
        RECEIVED.add(method + " " + path);

        long received = 0;
        byte[] buffer = new byte[8192];
        for (int read; (read = exchange.getRequestBody().read(buffer)) != -1;) {
            received += read;
        }
        if (isResumable(path)) {
            uploadOffset = "POST".equals(method) ? 0 : uploadOffset + received;
            exchange.getResponseHeaders().set("Location", host + RESUMABLE + "/sample");
            exchange.getResponseHeaders().set("Upload-Offset", Long.toString(uploadOffset));
            exchange.sendResponseHeaders("POST".equals(method) ? 201 : 204, -1);
        } else {
            byte[] body = new JSONObject().put("ok", "ASSEMBLY_COMPLETED").put("assembly_id", ID)
                    .put("assembly_ssl_url", host + "/assemblies/" + ID).put("tus_url", host + RESUMABLE + "/")
                    .toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
        exchange.close();
    }

    @Test
    void everyPublicMethodIsAccountedFor() {
        Set<String> sampled = SENT_BY.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
        Set<String> unaccounted = new TreeSet<>(PUBLIC_METHODS.keySet());
        unaccounted.removeAll(sampled);
        unaccounted.removeAll(NO_REQUEST.keySet());
        Assertions.assertEquals(Collections.emptySet(), unaccounted, "Add a sample call or a noRequest() entry");

        Set<String> stale = new TreeSet<>(NO_REQUEST.keySet());
        stale.removeIf(name -> PUBLIC_METHODS.containsKey(name) && !sampled.contains(name));
        Assertions.assertEquals(Collections.emptySet(), stale, "Remove these outdated noRequest() entries");
    }

    @Test
    @Tag("api-coverage")
    @Timeout(value = 6 * TIMEOUT_SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void coverageMatchesBaseline() throws IOException {
        // A literal path sorts before a template at the same position, because '{' sorts after letters.
        Map<String, Map<String, String>> document = readDocument();
        Map<String, Set<String>> sent = new TreeMap<>();
        SENT_BY.forEach((request, methods) -> {
            String method = request.substring(0, request.indexOf(' ') + 1);
            String path = request.substring(method.length());
            String plainPath = isResumable(path) ? path.replaceAll("/$", "") : path;
            String template = document.keySet().stream().filter(key -> plainPath.matches(
                    "\\Q" + key.replaceAll("\\{[^}]*}", "\\\\E[^/]+\\\\Q") + "\\E")).findFirst().orElse(path);
            sent.computeIfAbsent(method + template, key -> new TreeSet<>()).addAll(methods);
        });

        Set<String> lines = new TreeSet<>();
        document.forEach((path, ids) -> ids.forEach((method, id) -> {
            Set<String> methods = sent.remove(method + " " + path);
            String status = isResumable(path) ? "resumable " : methods == null ? "missing " : "supported ";
            lines.add(status + id + (methods == null ? "" : " <- " + String.join(", ", methods)));
        }));
        sent.forEach((request, methods) -> lines.add("outside " + request + " <- " + String.join(", ", methods)));

        System.out.printf("%n%d API operations supported, %d missing. The library tus-java-client sends the resumable"
                + " requests.%n%s%n", count(lines, "supported "), count(lines, "missing "), String.join("\n", lines));
        compareWithBaseline(lines);
    }

    private static long count(Set<String> lines, String status) {
        return lines.stream().filter(line -> line.startsWith(status)).count();
    }

    private static boolean isResumable(String path) {
        return path.equals(RESUMABLE) || path.startsWith(RESUMABLE + "/");
    }

    private static void compareWithBaseline(Set<String> actual) throws IOException {
        if ("1".equals(System.getenv("UPDATE_API_COVERAGE"))) {
            Files.write(BASELINE, actual, StandardCharsets.UTF_8);
        }
        Set<String> baseline = new TreeSet<>(Files.readAllLines(BASELINE, StandardCharsets.UTF_8));
        List<String> changes = new ArrayList<>();
        actual.stream().filter(line -> !baseline.contains(line)).forEach(line -> changes.add("add line:    " + line));
        baseline.stream().filter(line -> !actual.contains(line)).forEach(line -> changes.add("remove line: " + line));
        Assertions.assertTrue(changes.isEmpty(), "API coverage changed. If this is intended, edit " + BASELINE
                + " or run UPDATE_API_COVERAGE=1 ./gradlew apiCoverage\n" + String.join("\n", changes));
    }

    // Reads the operation IDs by path and HTTP method.
    private static Map<String, Map<String, String>> readDocument() throws IOException {
        String file = System.getenv("TRANSLOADIT_OPENAPI");
        Map<String, Map<String, String>> document = new TreeMap<>();
        URLConnection connection = (file == null || file.isEmpty()
                ? new URL(DOCUMENT_URL) : Paths.get(file).toUri().toURL()).openConnection();
        connection.setConnectTimeout(TIMEOUT_SECONDS * 1000);
        connection.setReadTimeout(TIMEOUT_SECONDS * 1000);
        try (Reader in = new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8)) {
            JSONObject paths = new JSONObject(new JSONTokener(in)).getJSONObject("paths");
            for (String path : paths.keySet()) {
                JSONObject item = paths.getJSONObject(path);
                Assertions.assertFalse(item.has("$ref"), "Unsupported $ref as path item: " + path);
                Assertions.assertTrue(path.matches("(/([^/{}]+|\\{[^/{}]+}))+"), "Unsupported path template: " + path);
                for (String method : item.keySet()) {
                    if (method.matches("get|put|post|delete|options|head|patch|trace")) {
                        document.computeIfAbsent(path, key -> new TreeMap<>()).put(method.toUpperCase(Locale.ROOT),
                                item.getJSONObject(method).getString("operationId"));
                    }
                }
            }
        }
        return document;
    }
}

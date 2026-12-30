package com.transloadit.sdk;

import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.response.AssemblyResponse;
import com.transloadit.sdk.response.ListResponse;
import com.transloadit.sdk.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockserver.client.MockServerClient;
import org.mockserver.junit.jupiter.MockServerExtension;
import org.mockserver.junit.jupiter.MockServerSettings;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unit test for {@link Transloadit} class. Api-Responses are simulated by mocking the server's response.
 */
@ExtendWith(MockServerExtension.class)  // MockServerExtension is used to start and stop the MockServer
@MockServerSettings(ports = MockHttpService.PORT) // MockServerSettings is used to define the port of the MockServer
public class TransloaditTest extends MockHttpService {
    /**
     * MockServerClient makes HTTP requests to a MockServer instance.
     */
    private final MockServerClient mockServerClient = new MockServerClient("localhost", MockHttpService.PORT);

    /**
     * Runs after each test run and resets the mockServerClient.
     */
   @AfterEach
    public void tearDown() {
        mockServerClient.reset();
    }

    /**
     * Checks if the host URL set in the Transloadit-Client matches the expectation.
     */
    @Test
    public void getHostUrl() {
        Assertions.assertEquals(transloadit.getHostUrl(), "http://localhost:" + PORT);
    }

    /**
     * Tests if {@link Transloadit#getAssembly(String)} returns the specified Assembly's response
     * by verifying the assembly_id and host URL.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     * @throws IOException             if Test resource "assembly.json" is missing.
     */

    /**
     * Verifies constructor overload that accepts a SignatureProvider enables signing.
     */
    @Test
    public void constructorWithSignatureProviderEnablesSigning() {
        SignatureProvider provider = params -> "signature";
        Transloadit urlClient = new Transloadit("KEY", provider, "http://localhost:" + PORT);
        Transloadit defaultClient = new Transloadit("KEY", provider);

        Assertions.assertSame(provider, urlClient.getSignatureProvider());
        Assertions.assertSame(provider, defaultClient.getSignatureProvider());
        Assertions.assertTrue(urlClient.shouldSignRequest);
        Assertions.assertTrue(defaultClient.shouldSignRequest);
        Assertions.assertNull(urlClient.secret);
        Assertions.assertNull(defaultClient.secret);
    }

    /**
     * Throws when enabling signing without secret or provider.
     */
    @Test
    public void setRequestSigningWithoutCredentialsThrows() {
        Transloadit client = new Transloadit("KEY", (String) null, 5 * 60, "http://localhost:" + PORT);
        Assertions.assertThrows(LocalOperationException.class, () -> client.setRequestSigning(true));
    }

    /**
     * Ensures setSignatureProvider flips signing state depending on secret availability.
     */
    @Test
    public void setSignatureProviderTogglesSigningBasedOnSecret() {
        Transloadit noSecret = new Transloadit("KEY", (String) null, 5 * 60, "http://localhost:" + PORT);
        Assertions.assertFalse(noSecret.shouldSignRequest);

        SignatureProvider provider = params -> "signature";
        noSecret.setSignatureProvider(provider);
        Assertions.assertTrue(noSecret.shouldSignRequest);

        noSecret.setSignatureProvider(null);
        Assertions.assertFalse(noSecret.shouldSignRequest);

        Transloadit withSecret = new Transloadit("KEY", "SECRET", "http://localhost:" + PORT);
        withSecret.setSignatureProvider(null);
        Assertions.assertTrue(withSecret.shouldSignRequest);

        Transloadit withSecretDefaultUrl = new Transloadit("KEY", "SECRET");
        withSecretDefaultUrl.setSignatureProvider(provider);
        Assertions.assertTrue(withSecretDefaultUrl.shouldSignRequest);
        Assertions.assertSame(provider, withSecretDefaultUrl.getSignatureProvider());
    }

    @Test
    public void getAssembly() throws LocalOperationException, RequestException, IOException {
        mockServerClient.when(HttpRequest.request()
                        .withPath("/assemblies/76fe5df1c93a0a530f3e583805cf98b4").withMethod("GET"))
                .respond(HttpResponse.response().withBody(getJson("assembly.json")));

        AssemblyResponse assembly = transloadit.getAssembly("76fe5df1c93a0a530f3e583805cf98b4");

        Assertions.assertEquals(assembly.getId(), "76fe5df1c93a0a530f3e583805cf98b4");
        Assertions.assertEquals(assembly.getUrl(), "http://localhost:9040/assemblies/76fe5df1c93a0a530f3e583805cf98b4");
    }

    /**
     * Tests if {@link Transloadit#getAssemblyByUrl(String)} returns the correct {@link AssemblyResponse} for specified
     * {@link Assembly}. The Test validates the assembly_id and host URL.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     * @throws IOException             if Test resource "assembly.json" is missing.
     */
    @Test
    public void getAssemblyByUrl() throws LocalOperationException, RequestException, IOException {
        mockServerClient.when(HttpRequest.request()
                        .withPath("/assemblies/76fe5df1c93a0a530f3e583805cf98b4").withMethod("GET"))
                .respond(HttpResponse.response().withBody(getJson("assembly.json"))
                );

        AssemblyResponse assembly = transloadit
                .getAssemblyByUrl(transloadit.getHostUrl() + "/assemblies/76fe5df1c93a0a530f3e583805cf98b4");

        Assertions.assertEquals(assembly.getId(), "76fe5df1c93a0a530f3e583805cf98b4");
        Assertions.assertEquals(assembly.getUrl(), "http://localhost:9040/assemblies/76fe5df1c93a0a530f3e583805cf98b4");
    }

    /**
     * Tests if sending an cancel request for an running Assembly with {@link Transloadit#cancelAssembly(String)} works.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     * @throws IOException             if Test resource "cancel_assembly.json" is missing.
     */
    @Test
    public void cancelAssembly() throws LocalOperationException, RequestException, IOException {
        mockServerClient.when(HttpRequest.request()
                        .withPath("/assemblies/76fe5df1c93a0a530f3e583805cf98b4").withMethod("DELETE"))
                .respond(HttpResponse.response().withBody(getJson("cancel_assembly.json")));

        AssemblyResponse assembly = transloadit
                .cancelAssembly(transloadit.getHostUrl() + "/assemblies/76fe5df1c93a0a530f3e583805cf98b4");

        Assertions.assertEquals(assembly.json().getString("ok"), "ASSEMBLY_CANCELED");
    }

    /**
     * Proves the functionality of {@link Transloadit#listAssemblies()} by checking the size of the returned list.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     * @throws IOException             if Test resource "assemblies.json" is missing.
     */
    /**
     * Checks listAssemblies parses the returned JSON into count and items correctly.
     */
    @Test
    public void listAssembliesParsesItems() throws RequestException, LocalOperationException, IOException {
        mockServerClient.when(HttpRequest.request()
                        .withPath("/assemblies").withMethod("GET"))
                .respond(HttpResponse.response().withBody(getJson("assemblies_with_items.json")));

        ListResponse assemblies = transloadit.listAssemblies();
        Assertions.assertEquals(2, assemblies.size());
        Assertions.assertEquals(2, assemblies.getItems().length());
        Assertions.assertEquals("abcd1234", assemblies.getItems().getJSONObject(0).getString("assembly_id"));
        Assertions.assertEquals("efgh5678", assemblies.getItems().getJSONObject(1).getString("assembly_id"));
    }

    @Test
    public void listAssemblies() throws RequestException, LocalOperationException, IOException {

        mockServerClient.when(HttpRequest.request()
                        .withPath("/assemblies").withMethod("GET"))
                .respond(HttpResponse.response().withBody(getJson("assemblies.json")));

        ListResponse assemblies = transloadit.listAssemblies();
        Assertions.assertEquals(assemblies.size(), 0);
    }

    /**
     * Proves functionality of {@link Transloadit#getTemplate(String)} by requesting a specific template and verifying
     * the mock-api-response's Assembly-ID and status ("TEMPLATE_FOUND").
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     * @throws IOException             if Test resource "template.json" is missing.
     */
    @Test
    public void getTemplate() throws RequestException, LocalOperationException, IOException {
        mockServerClient.when(HttpRequest.request()
                        .withPath("/templates/76fe5df1c93a0a530f3e583805cf98b4").withMethod("GET"))
                .respond(HttpResponse.response().withBody(getJson("template.json")));

        Response template = transloadit.getTemplate("76fe5df1c93a0a530f3e583805cf98b4");

        Assertions.assertEquals(template.json().get("template_id"), "76fe5df1c93a0a530f3e583805cf98b4");
        Assertions.assertEquals(template.json().get("ok"), "TEMPLATE_FOUND");
    }

    /**
     * Proves that {@link Transloadit#updateTemplate(String, Map)} sends a PUT - request and verifies that the
     * {@link Response} receives the mockserver's answer "TEMPLATE_UPDATED".
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     * @throws IOException             if Test resource "update_template.json" is missing.
     */
    @Test
    public void updateTemplate()
            throws RequestException, LocalOperationException, IOException {
        mockServerClient.when(HttpRequest.request()
                        .withPath("/templates/55c965a063a311e6ba2d379ef10b28f7").withMethod("PUT"))
                .respond(HttpResponse.response().withBody(getJson("update_template.json")));

        Response template = transloadit.updateTemplate("55c965a063a311e6ba2d379ef10b28f7",
                new HashMap<String, Object>());

        Assertions.assertEquals(template.json().get("ok"), "TEMPLATE_UPDATED");
    }

    /**
     * Proves that {@link Transloadit#deleteTemplate(String)} sends a DELETE - request and verifies that the
     * {@link Response} receives the mockserver's answer "TEMPLATE_DELETED".
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     * @throws IOException             if Test resource "delete_template.json" is missing.
     */
    @Test
    public void deleteTemplate()
            throws LocalOperationException, RequestException, IOException {
        mockServerClient.when(HttpRequest.request()
                        .withPath("/templates/11148db0ec4f11e6a05ca3d04d2a53e6").withMethod("DELETE"))
                .respond(HttpResponse.response().withBody(getJson("delete_template.json")));

        Response deletedTemplate = transloadit.deleteTemplate("11148db0ec4f11e6a05ca3d04d2a53e6");
        Assertions.assertEquals(deletedTemplate.json().get("ok"), "TEMPLATE_DELETED");
    }

    /**
     * Proves the functionality of {@link Transloadit#listTemplates()} by checking the size of the returned list.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     * @throws IOException             if Test resource "templates.json" is missing.
     */
    @Test
    public void listTemplates() throws RequestException, LocalOperationException, IOException {
        mockServerClient.when(HttpRequest.request()
                        .withPath("/templates").withMethod("GET"))
                .respond(HttpResponse.response().withBody(getJson("templates.json")));

        ListResponse templates = transloadit.listTemplates();
        Assertions.assertEquals(templates.size(), 0);
    }

    /**
     * Verifies that {@link Transloadit#getBill(int, int)} sends a GET request and checks the ID of the returned
     * invoice.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     * @throws IOException             if Test resource "templates.json" is missing.
     */
    @Test
    public void getBill() throws LocalOperationException, RequestException, IOException {
        mockServerClient.when(HttpRequest.request()
                        .withPath("/bill/2016-09").withMethod("GET"))
                .respond(HttpResponse.response().withBody(getJson("bill.json")));

        Response bill = transloadit.getBill(9, 2016);
        Assertions.assertEquals(bill.json().get("invoice_id"), "76fe5df1c93a0a530f3e583805cf98b4");
    }

    /**
     * Verifies that {@link Transloadit#getBill(int, int)} requests the month in ASCII digits, even if the default
     * locale uses other digits.
     *
     * @throws LocalOperationException if building the request goes wrong.
     * @throws RequestException        if communication with the server goes wrong.
     * @throws IOException             if Test resource "bill.json" is missing.
     */
    @Test
    public void getBillWithNonAsciiDigitLocale() throws LocalOperationException, RequestException, IOException {
        mockServerClient.when(HttpRequest.request()
                        .withPath("/bill/2016-09").withMethod("GET"))
                .respond(HttpResponse.response().withBody(getJson("bill.json")));

        Locale defaultLocale = Locale.getDefault(Locale.Category.FORMAT);
        Response bill;
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("th-TH-u-nu-thai"));
            Assertions.assertNotEquals("09", String.format("%02d", 9));  // verify, that the locale has an effect
            bill = transloadit.getBill(9, 2016);
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, defaultLocale);
        }
        Assertions.assertEquals("76fe5df1c93a0a530f3e583805cf98b4", bill.json().get("invoice_id"));
    }

    /**
     * Tests if the methods {@link Transloadit#getQualifiedErrorsForRetry()} and
     * {@link Transloadit#setQualifiedErrorsForRetry(ArrayList)} are working as supposed.
     */
    @Test
    public void getAndSetqualifiedErrorsForRetry() {
        ArrayList<String> exceptionTemplate = new ArrayList<String>();
        exceptionTemplate.add("java.net.SocketTimeoutException");
        exceptionTemplate.add("Socket.blah.Exception");

        Assertions.assertEquals(1, transloadit.getQualifiedErrorsForRetry().size());
        ArrayList<String> exceptionsSet = transloadit.getQualifiedErrorsForRetry();
        exceptionsSet.add("Socket.blah.Exception");

        transloadit.setQualifiedErrorsForRetry(exceptionsSet);

        exceptionsSet = transloadit.getQualifiedErrorsForRetry();

        for (int i = 0; i < exceptionsSet.size(); i++) {
            Assertions.assertEquals(exceptionTemplate.get(i), exceptionsSet.get(i));
        }
    }

    /**
     * Test if timeout setting works properly.
     * @throws LocalOperationException if setting the timeout goes wrong.
     */
    @Test
    public void getAndSetTimeoutRetry() throws LocalOperationException {
        int timeout = 5;
        Assertions.assertEquals(0, transloadit.getRetryDelay());
        transloadit.setRetryDelay(timeout);
        Assertions.assertEquals(timeout, transloadit.getRetryDelay());
        Exception exception = new Exception();
        try {
            transloadit.setRetryDelay(-timeout);
        } catch (LocalOperationException e) {
            exception = e;
        }
        Assertions.assertInstanceOf(LocalOperationException.class, exception);

    }

    /**
     * Tests if the version Info is obtained correctly with {@link Transloadit#loadVersionInfo()}.
     */
    @Test
    public void loadVersionInfo() {
        String info = transloadit.loadVersionInfo();
        Pattern versionPattern = Pattern.compile(
                "^[a-z-]*[:]([0-9]+)\\.([0-9]+)\\.([0-9]+)$", Pattern.CASE_INSENSITIVE);
        Matcher matcher = versionPattern.matcher(info);
        Assertions.assertTrue(matcher.find());
    }

    /**
     * Smart CDN signing should fail when no secret is configured.
     */
    @Test
    public void getSignedSmartCDNUrlWithoutSecretThrows() {
        Transloadit client = new Transloadit("foo_key", params -> "ignored");
        Map<String, List<String>> params = new HashMap<>();
        params.put("foo", Collections.singletonList("bar"));

        Assertions.assertThrows(LocalOperationException.class, () ->
                client.getSignedSmartCDNUrl("workspace", "template", "input", params));
    }

    /**
     * Smart CDN signing works when no optional parameters are provided.
     */
    @Test
    @SuppressWarnings("checkstyle:linelength")
    public void getSignedSmartCDNUrlHandlesNullParams() throws LocalOperationException {
        Transloadit client = new Transloadit("foo_key", "foo_secret");
        long expiresAt = Instant.parse("2024-05-01T01:00:00.000Z").toEpochMilli();
        String url = client.getSignedSmartCDNUrl("foo_workspace", "foo_template", "foo/input", null, expiresAt);
        Assertions.assertTrue(url.contains("auth_key=foo_key"));
        Assertions.assertTrue(url.contains("sig=sha256"));
    }

    /**
     * Test if the SDK can generate a correct signed Smart CDN URL.
     */
    @Test
    @SuppressWarnings("checkstyle:linelength")
    public void getSignedSmartCDNURL() throws LocalOperationException {
        Transloadit client = new Transloadit("foo_key", "foo_secret");
        Map<String, List<String>> params = new HashMap<>();
        params.put("foo", Collections.singletonList("bar"));
        params.put("aaa", Arrays.asList("42", "21")); // Must be sorted before `foo`

        long expiresAt = Instant.parse("2024-05-01T01:00:00.000Z").toEpochMilli();
        String url = client.getSignedSmartCDNUrl(
                "foo_workspace",
                "foo_template",
                "foo/input",
                params,
                expiresAt
        );
        String expectedUrl = "https://foo_workspace.tlcdn.com/foo_template/foo%2Finput?aaa=42&aaa=21&auth_key=foo_key&exp=1714525200000&foo=bar&sig=sha256%3A9a8df3bb28eea621b46ec808a250b7903b2546be7e66c048956d4f30b8da7519";
        Assertions.assertEquals(expectedUrl, url);
    }

    /**
     * File names with special characters are encoded like in the JavaScript implementation, which produced the
     * expected URLs.
     */
    @Test
    @SuppressWarnings("checkstyle:linelength")
    public void getSignedSmartCDNUrlEncodesInput() throws LocalOperationException {
        assertSmartCDNUrlForInput("my holiday photo (1).jpg",
                "my%20holiday%20photo%20(1).jpg", "d2b2404772e4022aff49ce26805a4971635ef698cbfaa2543da49e0397099462");
        assertSmartCDNUrlForInput("it's*great!.jpg",
                "it's*great!.jpg", "f8e8f275d8739f506e616dd56aa0da5654343f6cc0ab72e0108674116175b0c2");
        assertSmartCDNUrlForInput("a+b~c&d=e%f%20g.jpg",
                "a%2Bb~c%26d%3De%25f%2520g.jpg", "25bfcd86f556151c738e1000ef40d2386ec03f06fbd3f1274622a0bb594791de");
        assertSmartCDNUrlForInput("/a//b c/",
                "%2Fa%2F%2Fb%20c%2F", "065369e3cd7dfa905d516fe1f49a3e0b6c62814b7052a1754832826ed0cb510d");
        assertSmartCDNUrlForInput("\u00fcber/\u65e5\u672c.jpg",
                "%C3%BCber%2F%E6%97%A5%E6%9C%AC.jpg", "10b27a6df2cd4fd810ec87b3cc01d8199881272f4a788b1c325b0448ba08d71e");
        assertSmartCDNUrlForInput("\ud83d\ude00.jpg",
                "%F0%9F%98%80.jpg", "e9ff4022b0935c19b312c19f2c6513b3c0647238cb68aaca0df2665436d0ddd0");
        assertSmartCDNUrlForInput("",
                "", "419c7d4d49bbb1703399cd006dc72d012d717fc8c7973736eb49bf8560772424");
        assertSmartCDNUrlForInput("a?b#c:d@e$f,g;h\"i<j>[k]\\l|m^n`o{p}\n\t-_.",
                "a%3Fb%23c%3Ad%40e%24f%2Cg%3Bh%22i%3Cj%3E%5Bk%5D%5Cl%7Cm%5En%60o%7Bp%7D%0A%09-_.", "d8b209b735d3bd72b517da0f2c597a028fbfe97550d4a45dd9ab82b62793db66");
    }

    private void assertSmartCDNUrlForInput(String input, String encodedInput, String signature) throws LocalOperationException {
        Transloadit client = new Transloadit("foo_key", "foo_secret");
        String url = client.getSignedSmartCDNUrl("foo_workspace", "foo_template", input, null, 1714525200000L);
        Assertions.assertEquals("https://foo_workspace.tlcdn.com/foo_template/" + encodedInput
                + "?auth_key=foo_key&exp=1714525200000&sig=sha256%3A" + signature, url);
    }

    /**
     * The workspace and the Template are encoded in the same way as the input.
     */
    @Test
    @SuppressWarnings("checkstyle:linelength")
    public void getSignedSmartCDNUrlEncodesWorkspaceAndTemplate() throws LocalOperationException {
        Transloadit client = new Transloadit("foo_key", "foo_secret");
        String url = client.getSignedSmartCDNUrl("my work (1)~", "my tpl!'*+(2)~", "foo/input", null, 1714525200000L);
        String expectedUrl = "https://my%20work%20(1)~.tlcdn.com/my%20tpl!'*%2B(2)~/foo%2Finput?auth_key=foo_key&exp=1714525200000&sig=sha256%3A43e82a54d4a7e8b5cbdf2d63512dac3b23b2fd6ab58c4728e682e133397cc8a0";
        Assertions.assertEquals(expectedUrl, url);
    }

    /**
     * Query parameters use form encoding, are sorted by name and keep the order of repeated values.
     */
    @Test
    @SuppressWarnings("checkstyle:linelength")
    public void getSignedSmartCDNUrlEncodesAndSortsParams() throws LocalOperationException {
        Transloadit client = new Transloadit("foo_key", "foo_secret");
        Map<String, List<String>> params = new HashMap<>();
        params.put("z key(1)~", Collections.singletonList("a b(c)!'*+~&=%/%20"));
        params.put("\u00fc", Collections.singletonList("\u65e5\u672c \ud83d\ude00"));
        params.put("empty", Collections.singletonList(""));
        params.put("rep", Arrays.asList("b", "a", "", "b"));
        params.put("none", Collections.emptyList());
        params.put("B", Collections.singletonList("1"));
        params.put("a", Collections.singletonList("2"));
        params.put("\ue000", Collections.singletonList("bmp"));
        params.put("\ud83d\ude00", Collections.singletonList("emoji"));
        params.put("a b", Collections.singletonList("3"));
        params.put("a+b", Collections.singletonList("4"));
        params.put("a-b", Collections.singletonList("5"));
        params.put("", Collections.singletonList("nokey"));

        String url = client.getSignedSmartCDNUrl("foo_workspace", "foo_template", "foo/input", params, 1714525200000L);
        String expectedUrl = "https://foo_workspace.tlcdn.com/foo_template/foo%2Finput?=nokey&B=1&a=2&a+b=3&a%2Bb=4&a-b=5&auth_key=foo_key&empty=&exp=1714525200000&rep=b&rep=a&rep=&rep=b&z+key%281%29%7E=a+b%28c%29%21%27*%2B%7E%26%3D%25%2F%2520&%C3%BC=%E6%97%A5%E6%9C%AC+%F0%9F%98%80&%F0%9F%98%80=emoji&%EE%80%80=bmp&sig=sha256%3A070c666a254db3c1c19370e55943679869cb715e127c8da980d65a652f4a1452";
        Assertions.assertEquals(expectedUrl, url);
    }

    /**
     * Values for the reserved parameters are replaced.
     */
    @Test
    public void getSignedSmartCDNUrlReplacesReservedParams() throws LocalOperationException {
        Transloadit client = new Transloadit("foo_key", "foo_secret");
        Map<String, List<String>> params = new HashMap<>();
        params.put("sig", Arrays.asList("x", "y"));
        params.put("auth_key", Collections.singletonList("x"));
        params.put("exp", Collections.singletonList("1"));

        Assertions.assertEquals(
                client.getSignedSmartCDNUrl("foo_workspace", "foo_template", "foo/input", null, 1714525200000L),
                client.getSignedSmartCDNUrl("foo_workspace", "foo_template", "foo/input", params, 1714525200000L));
    }
}

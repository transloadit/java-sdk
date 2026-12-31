package com.transloadit.sdk;

import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import org.apache.commons.codec.binary.Hex;
import org.jetbrains.annotations.Nullable;
import org.joda.time.Instant;
import org.joda.time.format.DateTimeFormat;
import org.joda.time.format.DateTimeFormatter;
import org.json.JSONException;
import org.json.JSONObject;

import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.URLConnection;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Transloadit tailored Http Request class.
 */
public class Request {
    /**
     * Characters that RFC 3986 allows in a path segment.
     */
    private static final String PATH_SEGMENT_CHARACTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            + "-._~!$&'()*+,;=:@";
    private static final long MAX_ERROR_BYTES = 1024 * 1024;
    // Longer waits than the API really asks for are replaced by the default.
    private static final double MAX_RETRY_IN_SECONDS = 3600;
    private static final String REDIRECT_REFUSED = "Refused to follow a redirect to another host.";
    private Transloadit transloadit;
    private OkHttpClient httpClient = new OkHttpClient();
    private int retryAttemptsRateLimitLeft;
    protected int retryAttemptsRequestExceptionLeft;
    private ArrayList<String> qualifiedErrorsForRetry;
    private int retryDelay;
    private String version;

    /**
     * Constructs a new instance of the {@link Request} object in to prepare a new HTTP-Request to the Transloadit API.
     * @param transloadit The {@link Transloadit} Client
     */
    Request(Transloadit transloadit) {
        this.transloadit = transloadit;
        this.retryAttemptsRateLimitLeft = transloadit.getRetryAttemptsRateLimit();
        this.retryAttemptsRequestExceptionLeft = transloadit.getRetryAttemptsRequestException();
        this.qualifiedErrorsForRetry = transloadit.getQualifiedErrorsForRetry();
        this.retryDelay = transloadit.getRetryDelay();
        this.version = transloadit.getVersionInfo();
        refuseRedirectsToOtherHosts();
    }

    /**
     * Makes this request fail instead of following a redirect to another scheme, host or port.
     */
    private void refuseRedirectsToOtherHosts() {
        httpClient = httpClient.newBuilder().addNetworkInterceptor(chain -> {
            Response response = chain.proceed(chain.request());
            String location = response.header("Location");
            if (response.isRedirect() && location != null) {
                HttpUrl from = chain.request().url();
                HttpUrl to = from.resolve(location);
                // It is null for other schemes and invalid addresses.
                if (to == null || !(to.scheme().equals(from.scheme()) && to.host().equals(from.host())
                        && to.port() == from.port())) {
                    response.close();
                    throw new IOException(REDIRECT_REFUSED);
                }
            }
            return response;
        }).build();
    }

    /**
     * Makes http GET request.
     * @param url url to make request to
     * @param params data to add to params field
     * @return {@link okhttp3.Response}
     * @throws RequestException
     * @throws LocalOperationException
     */
    okhttp3.Response get(String url, Map<String, Object> params)
            throws RequestException, LocalOperationException {
        String fullUrl = getFullUrl(url);
        okhttp3.Request request = new okhttp3.Request.Builder()
                .url(addUrlParams(fullUrl, toPayload(params)))
                .addHeader("Transloadit-Client", this.version)
                .build();

        try {
            return httpClient.newCall(request).execute();
        } catch (IOException e) {
            if (qualifiedForRetry(e)) {
                delayBeforeRetry();
                return get(url, params);
            } else {
                throw new RequestException(e);
            }
        }
    }

    /**
     * Makes HTTP GET request by calling {@link #get(String , Map<String, Object> ) } with empty params field.
     * @param url url to make request to
     * @return {@link okhttp3.Response}
     * @throws RequestException
     * @throws LocalOperationException
     */
    okhttp3.Response get(String url) throws RequestException, LocalOperationException {
        return get(url, new HashMap<String, Object>());
    }

    /**
     * Makes http POST request.
     * @param url url to make request to
     * @param params data to add to params field
     * @param extraData data to send along with request body, outside of params field.
     * @param files files to be uploaded along with the request.
     * @param fileStreams filestreams to be uploaded along with the request.
     * @return {@link okhttp3.Response}
     * @throws RequestException
     * @throws LocalOperationException
     */
    okhttp3.Response post(String url, Map<String, Object> params,
                          @Nullable Map<String, String> extraData,
                          @Nullable Map<String, File> files, @Nullable Map<String, InputStream> fileStreams)
            throws RequestException, LocalOperationException {

        Map<String, String> payload = toPayload(params);
        if (extraData != null) {
            payload.putAll(extraData);
        }

        Map<String, StreamRequestBody> streamBodies = new LinkedHashMap<String, StreamRequestBody>();
        if (fileStreams != null) {
            for (Map.Entry<String, InputStream> entry : fileStreams.entrySet()) {
                streamBodies.put(entry.getKey(), new StreamRequestBody(entry.getValue()));
            }
        }

        okhttp3.Request request = new okhttp3.Request.Builder().url(getFullUrl(url))
                .post(getBody(payload, files, streamBodies))
                .addHeader("Transloadit-Client", this.version)
                .build();

        try {
            Response response = httpClient.newCall(request).execute();
            if (retryAttemptsRateLimitLeft > 0 && canRepeat(streamBodies) && isRateLimited(response)) {
                return retryRateLimit(response, url, params, extraData, files, fileStreams);
            }

            return response;
        } catch (IOException e) {
            for (StreamRequestBody body : streamBodies.values()) {
                if (body.getReadError() != null) {
                    throw new LocalOperationException(body.getReadError());
                }
            }
            if (canRepeat(streamBodies) && qualifiedForRetry(e)) {
               delayBeforeRetry();
                return post(url, params, extraData, files, fileStreams);
            } else {
                throw new RequestException(e);
            }
        }
    }

    /**
     * Checks whether a request can be sent again. An input stream can't be sent from its start once it has been read.
     */
    private static boolean canRepeat(Map<String, StreamRequestBody> streamBodies) {
        for (StreamRequestBody body : streamBodies.values()) {
            if (body.hasBeenRead()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Makes http POST request by calling {@link #post(String, Map, Map, Map, Map)} with only url and params field
     * being set.
     * @param url url to make request to
     * @param params data to add to params field
     * @return {okhttp3.Response}
     * @throws RequestException
     * @throws LocalOperationException
     */
    okhttp3.Response post(String url, Map<String, Object> params)
            throws RequestException, LocalOperationException {
        return post(url, params, null, null, null);
    }

    /**
     * Makes http DELETE request.
     * @param url url to makes request to
     * @param params data to add to params field
     * @return {@link okhttp3.Response}
     * @throws RequestException
     * @throws LocalOperationException
     */
    okhttp3.Response delete(String url, Map<String, Object> params)
            throws RequestException, LocalOperationException {
        okhttp3.Request request = new okhttp3.Request.Builder()
                .url(getFullUrl(url))
                .delete(getBody(toPayload(params), null))
                .addHeader("Transloadit-Client", this.version)
                .build();

        try {
            return httpClient.newCall(request).execute();
        } catch (IOException e) {
            if (qualifiedForRetry(e)) {
             delayBeforeRetry();
                return delete(url, params);
            } else {
                throw new RequestException(e);
            }
        }
    }

    /**
     * Makes http PUT request.
     * @param url
     * @param data
     * @return
     * @throws RequestException
     * @throws LocalOperationException
     * @return {@link okhttp3.Response}
     */
    okhttp3.Response put(String url, Map<String, Object> data)
            throws RequestException, LocalOperationException {

        okhttp3.Request request = new okhttp3.Request.Builder()
                .url(getFullUrl(url))
                .put(getBody(toPayload(data), null))
                .addHeader("Transloadit-Client", this.version)
                .build();

        try {
            return httpClient.newCall(request).execute();
        } catch (IOException e) {
            if (qualifiedForRetry(e)) {
                delayBeforeRetry();
                return put(url, data);
            } else {
                throw new RequestException(e);
            }
        }
    }

    /**
     * Converts url path to the Transloadit full url.
     * Returns the url passed if it is already full.
     *
     * @param url
     * @return String
     */
    private String getFullUrl(String url) {
        return url.startsWith("https://") || url.startsWith("http://") ? url : transloadit.getHostUrl() + url;
    }

    /**
     * Encodes a value, such as an ID, as exactly one segment of a request path.
     *
     * @param value the unencoded value
     * @return the encoded path segment
     * @throws LocalOperationException if the value is empty or can't be expressed as a path segment.
     */
    static String escapePathSegment(@Nullable String value) throws LocalOperationException {
        // HTTP clients normalize "." and "..", even if the dots are encoded.
        if (value == null || value.matches("(\\.|%2[eE]){0,2}")) {
            throw new LocalOperationException("The provided ID must not be empty, \".\" or \"..\" (encoded or not).");
        }
        StringBuilder segment = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            // The API matches paths without decoding them, so characters that are allowed in a segment stay as is.
            if (PATH_SEGMENT_CHARACTERS.indexOf((char) (b & 0xff)) >= 0) {
                segment.append((char) b);
            } else {
                segment.append(String.format(Locale.ROOT, "%%%02X", b & 0xff));
            }
        }
        return segment.toString();
    }

    /**
     * Encodes a Template ID or name for a request path. The prefix of Builtin Templates keeps its slash, everything
     * else is encoded as exactly one path segment.
     *
     * @param id the unencoded Template ID or name
     * @return the encoded Template ID or name
     * @throws LocalOperationException if the value is empty or can't be expressed as a path segment.
     */
    static String escapeTemplateId(@Nullable String id) throws LocalOperationException {
        String builtin = "builtin/";
        if (id != null && id.startsWith(builtin)) {
            return builtin + escapePathSegment(id.substring(builtin.length()));
        }
        return escapePathSegment(id);
    }

    private String addUrlParams(String url, Map<String, ? extends Object> params) throws LocalOperationException {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, ? extends Object> entry : params.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }

            try {
                sb.append(URLEncoder.encode(entry.getKey(), "UTF-8")).append('=')
                        .append(URLEncoder.encode((String) entry.getValue(), "UTF-8"));
            } catch (UnsupportedEncodingException e) {
                throw new LocalOperationException(e);
            }
        }

        return url + "?" + sb.toString();
    }

    /**
     * Builds okhttp3 compatible request body with the data passed.
     *
     * @param data data to add to request body
     * @param files files to upload
     * @param streamBodies input streams to upload
     * @return {@link RequestBody}
     */
    private RequestBody getBody(Map<String, String> data, @Nullable Map<String, File> files,
                                Map<String, StreamRequestBody> streamBodies) throws LocalOperationException {
        MultipartBody.Builder builder = new MultipartBody.Builder().setType(MultipartBody.FORM);

        if (files != null) {
            for (Map.Entry<String, File> entry : files.entrySet()) {
                File file = entry.getValue();
                String mimeType = URLConnection.guessContentTypeFromName(file.getName());

                if (mimeType == null) {
                    mimeType = "application/octet-stream";
                }

                builder.addFormDataPart(entry.getKey(), file.getName(),
                        RequestBody.create(MediaType.parse(mimeType), file));
            }
        }

        for (Map.Entry<String, StreamRequestBody> entry : streamBodies.entrySet()) {
            // Without a file name, the API takes it for a text field. Resumable uploads use the same name.
            builder.addFormDataPart(entry.getKey(), entry.getKey(), entry.getValue());
        }

        for (Map.Entry<String, String> entry : data.entrySet()) {
            builder.addFormDataPart(entry.getKey(), entry.getValue());
        }

        RequestBody body = builder.build();
        return streamBodies.isEmpty() ? body : sendOnce(body);
    }

    /**
     * Keeps OkHttp from sending a body again on its own. A {@link MultipartBody} does not tell that its parts can only
     * be sent once.
     */
    private static RequestBody sendOnce(final RequestBody body) {
        return new RequestBody() {
            @Override
            public MediaType contentType() {
                return body.contentType();
            }

            @Override
            public boolean isOneShot() {
                return true;
            }

            @Override
            public void writeTo(BufferedSink sink) throws IOException {
                body.writeTo(sink);
            }
        };
    }

    private RequestBody getBody(Map<String, String> data, @Nullable Map<String, File> files)
            throws LocalOperationException {
        return getBody(data, files, Collections.<String, StreamRequestBody>emptyMap());
    }

    /**
     * Returns data tree structured as Transloadit expects it.
     *
     * @param data
     * @return {@link Map}
     * @throws LocalOperationException
     */
    private Map<String, String> toPayload(Map<String, Object> data) throws LocalOperationException {
        Map<String, Object> dataClone = new HashMap<String, Object>(data);
        dataClone.put("auth", getAuthData());
        dataClone.put("nonce", getNonce("AES", 256));

        Map<String, String> payload = new HashMap<String, String>();
        String paramsJson = jsonifyData(dataClone);
        payload.put("params", paramsJson);

        if (transloadit.shouldSignRequest) {
            String signature;

            if (transloadit.getSignatureProvider() != null) {
                // Use external signature provider
                try {
                    signature = transloadit.getSignatureProvider().generateSignature(paramsJson);
                } catch (Exception e) {
                    throw new LocalOperationException("Failed to generate signature using provider.", e);
                }
            } else {
                // Use built-in signature generation
                signature = getSignature(paramsJson);
            }

            payload.put("signature", signature);
        }
        return payload;
    }

    /**
     * converts Map of data to json string.
     *
     * @param data map data to converted to json
     * @return {@link String}
     */
    private String jsonifyData(Map<String, ? extends Object> data) {
        JSONObject jsonData = new JSONObject(data);

        return jsonData.toString();
    }

    /**
     *
     * @return Map containing authentication key and the time it expires
     */
    private Map<String, String> getAuthData() {
        Map<String, String> authData = new LinkedHashMap<String, String>();
        authData.put("key", transloadit.key);

        Instant expiryTime = Instant.now().plus(transloadit.duration * 1000);
        DateTimeFormatter formatter = DateTimeFormat
                .forPattern("Y/MM/dd HH:mm:ss+00:00")
                .withZoneUTC();

        authData.put("expires", formatter.print(expiryTime));

        return authData;
    }

    /**
     *
     * @param message String data that needs to be encrypted.
     * @return signature generate based on the message passed and the transloadit secret.
     */
    private String getSignature(String message) throws LocalOperationException {
        if (transloadit.secret == null) {
            throw new LocalOperationException("Cannot generate signature without a secret or signature provider.");
        }
        byte[] kSecret = transloadit.secret.getBytes(Charset.forName("UTF-8"));
        byte[] rawHmac = hmacSHA384(kSecret, message);
        byte[] hexBytes = new Hex().encode(rawHmac);
        String signature = "sha384:" + new String(hexBytes, Charset.forName("UTF-8"));
        return signature;
    }

    private byte[] hmacSHA384(byte[] key, String data) throws LocalOperationException {
        final String algorithm = "HmacSHA384";
        Mac mac;

        try {
            mac = Mac.getInstance(algorithm);
            mac.init(new SecretKeySpec(key, algorithm));
        } catch (NoSuchAlgorithmException e) {
            throw new LocalOperationException(e);
        } catch (InvalidKeyException e) {
            throw new LocalOperationException(e);
        }
        return mac.doFinal(data.getBytes(Charset.forName("UTF-8")));
    }

    /**
     * Generates a strong cryptographic nonce in order to make the request's signature unique.
     * @param cipher Algorithm to derive key with
     * @param lengthInBits Length of the generated key in bits
     * @return A Key formatted as String
     */
    protected String getNonce(String cipher, int lengthInBits) {
        KeyGenerator keyGenerator = null;
        try {
            keyGenerator = KeyGenerator.getInstance(cipher);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
        keyGenerator.init(lengthInBits);
         SecretKey secKey = keyGenerator.generateKey();
         String encodedKey = Base64.getEncoder().encodeToString(secKey.getEncoded());
        return encodedKey;
    }

    /**
     * Checks whether the API has refused a request because of its rate limit. The body can still be read afterwards.
     * @param response response of the API
     * @return true / false
     * @throws IOException if the body cannot be read
     */
    private static boolean isRateLimited(Response response) throws IOException {
        // Older versions of the API used 413. Other servers use it for requests which are too large.
        if (response.code() != 429 && response.code() != 413) {
            return false;
        }
        try {
            return "RATE_LIMIT_REACHED".equals(
                    new JSONObject(response.peekBody(MAX_ERROR_BYTES).string()).optString("error"));
        } catch (JSONException e) {
            return false;
        } catch (IOException e) {
            response.close();
            throw e;
        }
    }

    /**
     * Helper method, which performs a retryRateLimit action if a POST request has hit the servers rate limit.
     * All parameters of the failed POST request should be provided to this method.
     * @param response response to retryRateLimit
     * @param url url to make request to
     * @param params data to add to params field
     * @param extraData data to send along with request body, outside of params field.
     * @param files files to be uploaded along with the request.
     * @param fileStreams filestreams to be uploaded along with the request.
     * @return {@link okhttp3.Response}
     */
    private okhttp3.Response retryRateLimit(Response response, String url, Map<String, Object> params,
                                            @Nullable Map<String, String> extraData,
                                            @Nullable Map<String, File> files,
                                            @Nullable Map<String, InputStream> fileStreams)
            throws IOException, LocalOperationException, RequestException {
        retryAttemptsRateLimitLeft--;
        long timeToWait = 60000; // default server cooldown

        JSONObject json = new JSONObject(response.body().string());

        // Use server provided retryRateLimit time if available
        JSONObject info = json.optJSONObject("info");
        double retryIn = info == null ? Double.NaN : info.optDouble("retryIn");
        if (retryIn >= 0 && retryIn <= MAX_RETRY_IN_SECONDS) {
            // The API rounds to whole seconds, so that the time can be up to half a second too short.
            timeToWait = Math.round(retryIn * 1000) + 500 + new Random().nextInt(1000);
        }
        try {
            Thread.sleep(timeToWait);
        } catch (InterruptedException e) {
            throw new LocalOperationException(e);
        }
        return this.post(url, params, extraData, files, fileStreams);
    }

    /**
     * Determines whether the thrown Exception Qualifies for a retry Attempt. And reduces counter of remaining
     * retry attempts.
     * @param e Thrown Exception
     * @return true / false
     */
    protected boolean qualifiedForRetry(Exception e) {
        if (REDIRECT_REFUSED.equals(e.getMessage())) {
            // The API may have done its work before it redirected.
            return false;
        }
        String fullInformation = e.toString();
        for (String s : qualifiedErrorsForRetry) {
            if (fullInformation.contains(s)) {
                if (retryAttemptsRequestExceptionLeft > 0) {
                    retryAttemptsRequestExceptionLeft--; // reduces left over retry Attempts
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Method to let the current thread sleep for the length of the defined delay plus a random value
     * from 0 - 1000 ms. Default value of the defined delay is 0 ms.
     * @return Time in ms, which the current Thread has been sleeping.
     * @throws LocalOperationException if something went wrong whilst the Thread slept.
     */
    protected int delayBeforeRetry() throws LocalOperationException {
        int timeToWait = new Random().nextInt(1000) + retryDelay;
        try {
            Thread.sleep(timeToWait);
        } catch (InterruptedException e) {
            throw new LocalOperationException(e);
        }
        return timeToWait;
    }
}

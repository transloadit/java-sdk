package com.transloadit.sdk;

import com.launchdarkly.eventsource.ConnectStrategy;
import com.launchdarkly.eventsource.ErrorStrategy;
import com.launchdarkly.eventsource.RetryDelayStrategy;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.AssemblyResponse;
import io.tus.java.client.ProtocolException;
import io.tus.java.client.TusClient;
import io.tus.java.client.TusURLStore;
import io.tus.java.client.TusUpload;
// CHECKSTYLE:OFF
// Only needed for Java Doc
import io.tus.java.client.TusUploader;
// CHECKSTYLE:ON
import org.jetbrains.annotations.TestOnly;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * This class represents a new assembly being created.
 */
public class Assembly extends OptionsBuilder {
    private TusURLStore tusURLStore;
    protected String assemblyId;

    protected Map<String, File> files;
    protected Map<String, InputStream> fileStreams;
    protected TusClient tusClient;
    protected List<TusUpload> uploads;
    protected boolean shouldWaitForCompletion;
    protected AssemblyListener assemblyListener;
    protected AssemblyListener runnableAssemblyListener;

    protected ArrayList<TusUploadRunnable> threadList;
    private HashMap<String, Exception> threadExceptions;
    private int maxParallelUploads = 2;
    private ThreadPoolExecutor executor;

    private long uploadSize;
    private volatile long uploadedBytes;
    // Fingerprints of the uploads started last, and those of these uploads which are not complete yet.
    private Set<String> fingerprints = new HashSet<String>();
    private Set<TusUpload> incompleteUploads = new HashSet<TusUpload>();
    // Input streams which an upload has started to read.
    private final Set<InputStream> readStreams = Collections.synchronizedSet(
            Collections.newSetFromMap(new IdentityHashMap<InputStream, Boolean>()));
    // Whether the listener was already told about an error or abort of the uploads started last.
    private final AtomicBoolean isErrorReported = new AtomicBoolean();
    // Uploads whose input was opened by the SDK or a subclass, and not by the customer.
    private final Set<TusUpload> fileUploads = Collections.newSetFromMap(new ConcurrentHashMap<TusUpload, Boolean>());
    // Guards the start of the uploads, so that an abort happens either before all of them or after all of them.
    private final Object startLock = new Object();
    // The save() which has not started its uploads yet, or null.
    private SaveState pendingSave;
    // The save() whose uploads were started last, or null.
    private volatile SaveState startedSave;
    // Guards fingerprints and incompleteUploads. It is never held while calling code of the customer.
    private final Object completionLock = new Object();
    protected int uploadChunkSize = 0;

    /**
     * Calls {@link #Assembly(Transloadit, Steps, Map, Map)} with the transloadit
     * client as parameter.
     *
     * @param transloadit {@link Transloadit} the transloadit client.
     */
    public Assembly(Transloadit transloadit) {
        this(transloadit, new Steps(), new HashMap<String, File>(), new HashMap<String, Object>());
    }

    /**
     * Constructs a new instance of the Assembly object.
     *
     * @param transloadit {@link Transloadit} the transloadit client.
     * @param steps       {@link Steps} the steps to add to the assembly.
     * @param files       is a map of file names and files that are meant to be
     *                    uploaded.
     * @param options     map of extra options to be sent along with the request.
     */
    public Assembly(Transloadit transloadit, Steps steps, Map<String, File> files, Map<String, Object> options) {
        this.transloadit = transloadit;
        this.steps = steps;
        this.files = files;
        this.options = options;
        tusClient = new TusClient() {
            @Override
            public void prepareConnection(HttpURLConnection connection) {
                super.prepareConnection(connection);
                // With http.strictPostRedirect, the upload would continue at an address given by another host. The
                // host of a redirect is only known after following it, so redirects on the same host are refused too.
                connection.setInstanceFollowRedirects(false);
            }
        };
        tusClient.setHeaders(Collections.singletonMap("Transloadit-Client", transloadit.getVersionInfo()));
        tusURLStore = new SynchronizedURLStore();
        uploads = new ArrayList<TusUpload>();
        fileStreams = new HashMap<String, InputStream>();
        shouldWaitForCompletion = false;
        threadList = new ArrayList<TusUploadRunnable>();
        threadExceptions = new HashMap<String, Exception>();
        assemblyId = generateAssemblyID();
    }

    /**
     * Adds a file to your assembly. If the field name specified already exists, it
     * will override the content of the
     * existing name. This also means that previously added and similarly named
     * {@link java.io.FileInputStream FileInputStreams} will be replaced.
     *
     * @param file {@link File} the file to be uploaded.
     * @param name {@link String} the field name of the file when submitted
     *             Transloadit.
     */
    public void addFile(File file, String name) {
        files.put(name, file);

        // remove duplicate key
        if (fileStreams.containsKey(name)) {
            fileStreams.remove(name);
        }
    }

    /**
     * Adds a file to your assembly but automatically generates the field name of
     * the file.
     *
     * @param file {@link File} the file to be uploaded.
     */
    public void addFile(File file) {
        String name = "file";
        files.put(normalizeDuplicateName(name), file);
    }

    /**
     * Adds a file to your assembly. If the field name specified already exists, it
     * will override the content of the
     * existing name. This also means that previously added and similarly named
     * {@link java.io.File Files} will be replaced.
     * An input stream cannot be read again, so its upload is only continued after an error if nothing had been read
     * for the failed request. Uploads of a {@link java.io.File} are always continued.
     * Without resumable uploads, the stream is sent to its end, so saving the Assembly takes until the stream ends.
     * Before the Assembly is saved again, a stream which was already read must be replaced with this method.
     *
     * @param inputStream {@link InputStream} the file to be uploaded.
     * @param name        {@link String} the field name of the file when submitted
     *                    Transloadit.
     */
    public void addFile(InputStream inputStream, String name) {
        fileStreams.put(name, inputStream);
        readStreams.remove(inputStream);

        // remove duplicate key
        if (files.containsKey(name)) {
            files.remove(name);
        }
    }

    /**
     * Adds a file to your assembly but automatically genarates the name of the
     * file.
     *
     * @param inputStream {@link InputStream} the file to be uploaded.
     */
    public void addFile(InputStream inputStream) {
        String name = "file";
        fileStreams.put(normalizeDuplicateName(name), inputStream);
        readStreams.remove(inputStream);
    }

    /**
     * Removes file from your assembly.
     *
     * @param name field name of the file to remove.
     */
    public void removeFile(String name) {
        files.remove(name);

        fileStreams.remove(name);
    }

    /**
     * Sets a listener that should be called after the assembly is done executing.
     *
     * @param assemblyListener {@link AssemblyListener}
     */
    public void setAssemblyListener(AssemblyListener assemblyListener) {
        this.assemblyListener = assemblyListener;
        shouldWaitForCompletion = assemblyListener != null;
    }

    /**
     * Returns the listener that should be called after assembly executing has been
     * finished.
     *
     * @return {@link AssemblyListener}
     */
    public AssemblyListener getAssemblyListener() {
        return assemblyListener;
    }

    /**
     * Determine whether or not to wait till the assembly is complete after it is
     * saved.
     *
     * @deprecated use {@link #setAssemblyListener(AssemblyListener)} instead
     * @param shouldWaitForCompletion boolean value to determine whether or not to
     *                                wait till the assembly is complete
     */
    @Deprecated
    public void setShouldWaitForCompletion(boolean shouldWaitForCompletion) {
        this.shouldWaitForCompletion = shouldWaitForCompletion;
    }

    /**
     * Normalizes a duplicated filename by adding an underscore and a incrementing
     * number.
     *
     * @param name duplicated Filename
     * @return renamed filename
     */
    private String normalizeDuplicateName(String name) {
        for (int i = files.size(); files.containsKey(name); i++) {
            name += "_" + i;
        }

        for (int i = fileStreams.size(); fileStreams.containsKey(name); i++) {
            name += "_" + i;
        }

        return name;
    }

    /**
     * Returns the number of files that have been added for upload.
     *
     * @return the number of files that have been added for upload.
     */
    public int getNumberOfFiles() {
        return files.size() + fileStreams.size();
    }

    /**
     * Set custom Url Storage. This should be an implementation of
     * {@link TusURLStore}.
     *
     * @param store {@link TusURLStore} the storage instance.
     */
    public void setTusURLStore(TusURLStore store) {
        tusURLStore = store;
    }

    /**
     * Submits the configured assembly to Transloadit for processing.
     *
     * @param isResumable boolean value that tells the assembly whether or not to
     *                    use tus.
     * @return {@link AssemblyResponse} the response received from the Transloadit
     *         server.
     * @throws RequestException        if request to Transloadit server fails.
     * @throws LocalOperationException if something goes wrong while running
     *                                 non-http operations.
     */
    public AssemblyResponse save(boolean isResumable)
            throws RequestException, LocalOperationException {
        for (Map.Entry<String, InputStream> entry : fileStreams.entrySet()) {
            if (readStreams.contains(entry.getValue())) {
                throw new LocalOperationException("The input stream of " + entry.getKey() + " was already used by an "
                        + "earlier upload. Replace it with addFile() before saving the Assembly again.");
            }
        }
        // only do tus uploads if files will be uploaded
        if (isResumable && getNumberOfFiles() > 0) {
            SaveState save = new SaveState();
            synchronized (startLock) {
                pendingSave = save;
            }
            AssemblyResponse response = null;
            try {
                response = createAssemblyAndUpload(save);
            } finally {
                finishPreparation(save, response == null);
            }
            // The files of an aborted Assembly never arrive, so there is nothing to wait for.
            return shouldWaitWithoutSSE() && !save.isAborted ? waitTillComplete(response) : response;
        }

        startedSave = null;
        AssemblyResponse response = Transloadit.checkAssembly(new AssemblyResponse(
                createRequest().post(getCreationUrl(), options, null, files, fileStreams)));
        try {
            if (shouldWaitWithSSE() && !response.isFinished()) {
                listenToServerSentEvents(response);
            }
        } catch (JSONException e) {
            throw Transloadit.missingAssembly(response, e);
        }

        return shouldWaitWithoutSSE() ? waitTillComplete(response) : response;
    }

    private String getCreationUrl() {
        // Otherwise the API answers with a redirect if the Template or the options contain a redirect_url.
        return obtainUploadUrlSuffix() + "?redirect=false";
    }

    private Request createRequest() throws LocalOperationException {
        Request request = new Request(getClient());
        if (!steps.toMap().isEmpty()) {
            options.put("steps", steps.toMap());
        }
        return request;
    }

    private AssemblyResponse createAssemblyAndUpload(SaveState save) throws RequestException, LocalOperationException {
        Request request = createRequest();
        Map<String, String> tusOptions = new HashMap<String, String>();
        tusOptions.put("tus_num_expected_upload_files", Integer.toString(getNumberOfFiles()));

        AssemblyResponse response = Transloadit.checkAssembly(new AssemblyResponse(
                request.post(getCreationUrl(), options, tusOptions, null, null), true));

        try {
            // check if the assembly returned an error
            if (response.hasError()) {
                throw new RequestException("Request to Assembly failed: " + response.json().getString("error"));
            }

            if (save.isAborted) {
                return response;
            }

            if (shouldWaitWithSSE()) {
                save.eventsource = listenToServerSentEvents(response);
            }

            handleTusUpload(response);
        } catch (JSONException e) {
            throw Transloadit.missingAssembly(response, e);
        } catch (IOException e) {
            throw new LocalOperationException(e);
        } catch (ProtocolException e) {
            throw new RequestException(e);
        }
        return response;
    }

    /**
     * Ends the time in which an abort keeps the uploads from starting. If they have not started, because of an abort or
     * an error, their files are closed, and a later save() does not start them. An abort is reported only after that,
     * so that the listener can save the Assembly again.
     */
    private void finishPreparation(SaveState save, boolean isFailed) {
        synchronized (startLock) {
            // If an upload fails at once, its listener may already have started another save().
            if (pendingSave == save) {
                pendingSave = null;
            }
            if (save.isAborted) {
                // Another abort during the cleanup must not report anything.
                isErrorReported.set(true);
            }
        }
        if (isFailed || save.isAborted) {
            for (TusUpload upload : uploads) {
                new TusUploadRunnable(tusClient, upload, uploadChunkSize, this).closeFile();
            }
            uploads.clear();
            save.stopWaiting();
        }
        if (save.isAborted) {
            if (assemblyListener != null) {
                runnableAssemblyListener = getAssemblyListener();
            }
            isErrorReported.set(false);
            abortUploads(new LocalOperationException("Uploads aborted"));
        }
    }

    /**
     * Calls {@link #save(boolean)} with boolean isResumable = true.
     *
     * @return {@link AssemblyResponse} the response received from the Transloadit
     *         server.
     * @throws RequestException        if request to Transloadit server fails.
     * @throws LocalOperationException if something goes wrong while running
     *                                 non-http operations.
     */
    public AssemblyResponse save() throws LocalOperationException, RequestException {
        return this.save(true);
    }

    /**
     * If tus uploads are enabled, this method would be called by
     * {@link Assembly#save()} to handle the file uploads.
     *
     * @param response {@link AssemblyResponse}
     * @throws IOException       when there's a failure with file retrieval.
     * @throws ProtocolException when there's a failure with tus upload.
     */
    protected void handleTusUpload(AssemblyResponse response) throws IOException, ProtocolException {
        processTusFiles(response.getSslUrl(), response.getTusUrl());
        uploadTusFiles();
    }

    /**
     * Prepares all files added for tus uploads.
     *
     * @param assemblyUrl the assembly url affiliated with the tus upload.
     * @param tusUrl      the tus url affiliated with the tus upload.
     * @throws IOException when there's a failure with file retrieval.
     */
    protected void processTusFiles(String assemblyUrl, String tusUrl) throws IOException {
        tusClient.setUploadCreationURL(new URL(tusUrl));
        tusClient.enableResuming(tusURLStore);

        for (Map.Entry<String, File> entry : files.entrySet()) {
            processTusFile(entry.getValue(), entry.getKey(), assemblyUrl);
        }

        for (Map.Entry<String, InputStream> entry : fileStreams.entrySet()) {
            processTusFile(entry.getValue(), entry.getKey(), assemblyUrl);
        }
    }

    /**
     * Prepares all files added for tus uploads.
     *
     * @param assemblyUrl the assembly url affiliated with the tus upload.
     * @throws IOException       when there's a failure with file retrieval.
     * @throws ProtocolException when there's a failure with tus upload.
     * @deprecated ideally this method should make uploads to the tus url assigned
     *             to an assembly, but it doesn't
     */
    @Deprecated
    protected void processTusFiles(String assemblyUrl) throws IOException, ProtocolException {
        processTusFiles(assemblyUrl, getClient().getHostUrl() + "/resumable/files/");
    }

    /**
     * Prepares a file for tus upload.
     *
     * @param inputStream {@link InputStream}
     * @param fieldName   the form field name assigned to the file.
     * @param assemblyUrl the assembly url affiliated with the tus upload.
     * @throws IOException when there's a failure with reading the input stream.
     */
    protected void processTusFile(InputStream inputStream, String fieldName, String assemblyUrl) throws IOException {
        TusUpload upload = getTusUploadInstance(inputStream, fieldName, assemblyUrl);

        Map<String, String> metadata = new HashMap<String, String>();
        metadata.put("filename", fieldName);
        metadata.put("assembly_url", assemblyUrl);
        metadata.put("fieldname", fieldName);

        upload.setMetadata(metadata);

        uploads.add(upload);
    }

    /**
     * Prepares a file for tus upload.
     *
     * @param file        {@link File}
     * @param fieldName   the form field name assigned to the file.
     * @param assemblyUrl the assembly url affiliated with the tus upload.
     * @throws IOException when there's a failure with file retrieval.
     */

    protected void processTusFile(File file, String fieldName, String assemblyUrl) throws IOException {
        TusUpload upload = getTusUploadInstance(file);
        fileUploads.add(upload);
        // An upload belongs to one field of one Assembly and must not be continued for another one.
        upload.setFingerprint(getFingerprint("file", fieldName, upload.getFingerprint(), file.lastModified(),
                assemblyUrl));

        Map<String, String> metadata = new HashMap<String, String>();
        metadata.put("filename", file.getName());
        metadata.put("assembly_url", assemblyUrl);
        metadata.put("fieldname", fieldName);

        upload.setMetadata(metadata);

        uploads.add(upload);
    }

    /**
     * Returns the {@link TusUpload} instance that would be used to upload a file.
     *
     * @param inputStream {@link InputStream}
     * @param fieldName   {@link String} the field name assigned to the file
     * @param assemblyUrl {@link String} the assembly url
     * @return {@link TusUpload}
     * @throws IOException when there's a failure with reading the input stream.
     */
    protected TusUpload getTusUploadInstance(InputStream inputStream, String fieldName, String assemblyUrl)
            throws IOException {
        TusUpload tusUpload = new TusUpload();
        tusUpload.setInputStream(inputStream);
        // The content of a stream is unknown, so another stream must never continue its upload.
        tusUpload.setFingerprint(getFingerprint("stream", fieldName, UUID.randomUUID(), assemblyUrl));
        tusUpload.setSize(inputStream.available());

        return tusUpload;
    }

    /**
     * Returns the {@link TusUpload} instance that would be used to upload a file.
     *
     * @param file {@link File}
     * @return {@link TusUpload}
     * @throws FileNotFoundException when there's a failure with file retrieval.
     */
    protected TusUpload getTusUploadInstance(File file) throws FileNotFoundException {
        return new TusFileUpload(file);
    }

    /**
     * Joins the parts of a fingerprint as JSON, so that different parts never lead to the same fingerprint.
     *
     * @param parts the type of the upload and everything that identifies it
     * @return the fingerprint
     */
    private static String getFingerprint(Object... parts) {
        return new JSONArray(parts).toString();
    }

    /**
     * Calculates the expected uploadSize in Bytes.
     *
     * @return the expected cumulative upload size
     * @throws IOException Input Streams cannote be read
     */
    public long getUploadSize() throws IOException {
        long totalUploadSize = 0;
        for (Map.Entry<String, File> entry : files.entrySet()) {
            totalUploadSize += entry.getValue().length();
        }

        for (Map.Entry<String, InputStream> entry : fileStreams.entrySet()) {
            totalUploadSize += entry.getValue().available();
        }
        return totalUploadSize;
    }

    /**
     * Does the actual uploading of files (when tus is enabled).
     *
     * @throws IOException       when there's a failure with file retrieval.
     * @throws ProtocolException when there's a failure with tus upload.
     */
    protected void uploadTusFiles() throws IOException, ProtocolException {
        AssemblyListener localListener;
        if (assemblyListener == null) {
            runnableAssemblyListener = new AssemblyListener() {
                @Override
                public void onAssemblyFinished(AssemblyResponse response) {

                }

                @Override
                public void onError(Exception error) {

                }

                @Override
                public void onMetadataExtracted() {

                }

                @Override
                public void onAssemblyUploadFinished() {

                }

                @Override
                public void onFileUploadFinished(JSONObject uploadInformation) {

                }

                @Override
                public void onFileUploadPaused(String name) {

                }

                @Override
                public void onFileUploadResumed(String name) {

                }

                @Override
                public void onFileUploadProgress(long uploadedBytes, long totalBytes) {

                }

                @Override
                public void onAssemblyProgress(JSONObject progressPerOriginalFile) {

                }

                @Override
                public void onAssemblyResultFinished(JSONArray result) {

                }
            };
        } else {
            runnableAssemblyListener = getAssemblyListener();
        }
        synchronized (startLock) {
            if (pendingSave != null && pendingSave.isAborted) {
                // Cleaned up and reported at the end of save().
                return;
            }
        }
        uploadSize = getUploadSize();
        synchronized (this) {
            uploadedBytes = 0;
            isErrorReported.set(false);
        }
        synchronized (completionLock) {
            fingerprints = new HashSet<String>();
            for (TusUpload upload : uploads) {
                fingerprints.add(upload.getFingerprint());
            }
            incompleteUploads = new HashSet<TusUpload>(uploads);
        }
        synchronized (startLock) {
            if (pendingSave != null && pendingSave.isAborted) {
                // Cleaned up and reported at the end of save().
                return;
            }
            startedSave = pendingSave;
            pendingSave = null;
            executor = (ThreadPoolExecutor) Executors.newFixedThreadPool(maxParallelUploads);
            while (!uploads.isEmpty()) {
                final TusUpload tusUpload = uploads.remove(0);
                TusUploadRunnable tusUploadRunnable =
                        new TusUploadRunnable(tusClient, tusUpload, uploadChunkSize, this);
                synchronized (threadList) {
                    threadList.add(tusUploadRunnable);
                }
                executor.execute(tusUploadRunnable);
            }
            executor.shutdown();
        }
    }

    /**
     * Determines if the Client should wait until the Assembly execution is finished
     * by observing the
     * {@link AssemblyResponse} status.
     * <p>
     * Can only be {@code true} if <code>
     * {@link #shouldWaitForCompletion}  = true
     * </code> and no
     * {@link AssemblyListener} has been specified.
     * </p>
     *
     * @return
     *         <ul>
     *         <li>{@code true} if the client should wait for Assembly completion by
     *         observing the
     *         HTTP - Response;</li>
     *         <li>{@code false} if the client should not wait for completion by
     *         observing the HTTP - Response</li>
     *         </ul>
     * @see Assembly#save(boolean) Usage in Assembly.save()
     */
    protected boolean shouldWaitWithoutSSE() {
        return this.shouldWaitForCompletion && this.assemblyListener == null;
    }

    /**
     * Determines if the Client should wait until the Assembly execution is finished
     * by observing a server sent events (SSE).
     * <p>
     * Can only be {@code true} if
     * <code> {@link #shouldWaitForCompletion}  = true</code> and an
     * {@link AssemblyListener} has been specified.
     * </p>
     *
     * @return
     *         <ul>
     *         <li>{@code true} if the client should wait for Assembly completion by
     *         observing SSE</li>
     *         <li>{@code false} if the client should not wait for completion by
     *         observing the SSE.</li>
     *         </ul>
     * @see Assembly#save(boolean) Usage in Assembly.save()
     */
    protected boolean shouldWaitWithSSE() {
        return this.shouldWaitForCompletion && this.assemblyListener != null;
    }

    /**
     * Wait till the assembly is finished and then return the response of the
     * complete state.
     *
     * @param response         {@link AssemblyResponse}
     */
    private EventsourceRunnable listenToServerSentEvents(AssemblyResponse response) throws LocalOperationException {
        final URI sseUpdateStreamUrl = URI.create(response.getUpdateStreamUrl());
        final ConnectStrategy connectStrategy = ConnectStrategy.http(sseUpdateStreamUrl)
                .header("Transloadit-Client", transloadit.getVersionInfo())
                .connectTimeout(30, TimeUnit.SECONDS).readTimeout(1, TimeUnit.MINUTES);
        final RetryDelayStrategy retryStrategy = RetryDelayStrategy.defaultStrategy().maxDelay(3, TimeUnit.SECONDS);
        final ErrorStrategy errorStrategy = ErrorStrategy.alwaysContinue();
        final EventsourceRunnable eventsourceRunnable =
                new EventsourceRunnable(transloadit, response, assemblyListener, connectStrategy, retryStrategy, errorStrategy, false);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.execute(eventsourceRunnable);
        executor.shutdown();
        return eventsourceRunnable;
    }

    /**
     * Wait till the assembly is finished and then return the response of the
     * complete state.
     *
     * @param response {@link AssemblyResponse}
     * @return {@link AssemblyResponse}
     * @throws LocalOperationException if something goes wrong while running
     *                                 non-http operations.
     * @throws RequestException        if request to Transloadit server fails.
     */
    protected AssemblyResponse waitTillComplete(AssemblyResponse response)
            throws LocalOperationException, RequestException {
        SaveState save = startedSave;
        try {
            // wait for assembly to finish executing.
            while (!response.isFinished() && (save == null || !save.isMissingFiles)) {
                Thread.sleep(1000);
                if (save != null && save.isMissingFiles) {
                    break;
                }
                try {
                    response = transloadit.getAssemblyByUrl(response.getSslUrl());
                } catch (RequestException e) {
                    // Once files are missing, the reason for that matters more.
                    if (save == null || !save.isMissingFiles) {
                        throw e;
                    }
                }
            }
        } catch (InterruptedException e) {
            throw new LocalOperationException(e);
        } catch (JSONException e) {
            throw Transloadit.missingAssembly(response, e);
        }

        Exception failure = save == null || response.isFinished() ? null : save.failure.get();
        if (failure instanceof RequestException) {
            throw (RequestException) failure;
        }
        if (failure instanceof LocalOperationException) {
            throw (LocalOperationException) failure;
        }
        return response;
    }

    /**
     * Returns the uploadChunkSize which is used to determine after how many bytes
     * upload should the
     * {@link AssemblyListener#onFileUploadProgress(long, long)} callback be
     * triggered.
     *
     * @return uploadChunkSize
     */
    public int getUploadChunkSize() {
        return uploadChunkSize;
    }

    /**
     * Sets the uploadChunkSize which is used to determine after how many bytes
     * upload should the
     * {@link AssemblyListener#onFileUploadProgress(long, long)} callback be
     * triggered. If not set,
     * or if given the value of 0, the default set by {@link TusUploader} will be
     * used internally.
     *
     * @param uploadChunkSize the upload chunk size in bytes after which you want to
     *                        receive an upload progress
     */
    public void setUploadChunkSize(int uploadChunkSize) {
        this.uploadChunkSize = uploadChunkSize;
    }

    /**
     * This method sets how many uploads are performed simultaneously. If the number
     * of uploads exceeds the set value,
     * a queue is created and processed piece by piece.
     *
     * @param maxUploads maximum number of uploads, which are performed
     *                   simultaneously.
     */
    public void setMaxParallelUploads(int maxUploads) {
        this.maxParallelUploads = maxUploads;
    }

    /**
     * Returns current Assembly listener used by a {@link TusUploadRunnable}.
     *
     * @return {@link AssemblyListener}
     */
    public AssemblyListener getRunnableAssemblyListener() {
        return runnableAssemblyListener;
    }

    /**
     * Sets a custom Assembly listener used by a {@link TusUploadRunnable}.
     *
     * @param runnableAssemblyListener {@link AssemblyListener}
     */
    protected void setRunnableAssemblyListener(AssemblyListener runnableAssemblyListener) {
        this.runnableAssemblyListener = runnableAssemblyListener;
    }

    /***
     * Pause parallel file uploads.
     *
     * @throws LocalOperationException - If the pause operation fails inside the upload runnable.
     */
    public void pauseUploads() throws LocalOperationException {
        for (TusUploadRunnable thread : copyThreadList()) {
            thread.setPaused();
        }
    }

    /***
     * Resume parallel file uploads. This does not wait for the server: failing requests are retried
     * and finally reported to {@link AssemblyListener#onError(Exception)}.
     *
     * @throws LocalOperationException - Not thrown any more, only declared for compatibility.
     * @throws RequestException - Not thrown any more, only declared for compatibility.
     */
    public void resumeUploads() throws LocalOperationException, RequestException {
        for (TusUploadRunnable thread : copyThreadList()) {
            thread.setUnPaused();
        }
    }

    /**
     * Copies the thread list, because uploads can start and finish while it is being iterated.
     * The lock is not held during iteration, so that uploads are not blocked.
     *
     * @return the current upload threads
     */
    private List<TusUploadRunnable> copyThreadList() {
        synchronized (threadList) {
            return new ArrayList<TusUploadRunnable>(threadList);
        }
    }

    /**
     * Undocumented debug option, which is not intended for production use.
     * Providing custom Assembly IDs could lead to a security risk.
     *
     * @param assemblyId custom Assembly ID
     * @throws LocalOperationException if the provided id doesn't match the expected
     *                                 pattern.
     */
    @TestOnly
    public void setAssemblyId(String assemblyId) throws LocalOperationException {
        String id = assemblyId.toLowerCase();
        if (id.matches("[a-f0-9]{32}")) { // Check ID Format
            this.assemblyId = id;
        } else {
            throw new LocalOperationException("The provided Assembly ID doesn't match the expected pattern of "
                    + "\"[a-f0-9]{32}\"");
        }
    }

    /**
     * This Method is used to abort all parallel File uploads.
     * It informs the current {@link AssemblyListener} about the abortion.
     * If {@link #save(boolean)} is still creating the Assembly, its uploads are not started. The Assembly itself is
     * not cancelled. If files are missing because of the abort, the SDK stops waiting for the Assembly and closes the
     * connection for its events.
     * Without resumable uploads, the files are sent while creating the Assembly, and cannot be aborted.
     */
    public void abortUploads() {
        boolean isPending;
        ThreadPoolExecutor startedExecutor;
        List<TusUploadRunnable> startedUploads;
        synchronized (startLock) {
            isPending = pendingSave != null;
            if (isPending) {
                pendingSave.isAborted = true;
            }
            startedExecutor = executor;
            startedUploads = copyThreadList();
        }
        if (isPending) {
            // Uploads of an earlier save() may still be running. The current one reports the abort when it ends.
            stopUploads(startedExecutor, startedUploads);
        } else {
            abortUploads(new LocalOperationException("Uploads aborted"));
        }
    }

    /**
     * This Method is used to abort all parallel File uploads.
     * It informs the current {@link AssemblyListener} about the abortion.
     *
     * @param e {@link Exception that lead to the abortion}
     */
    protected void abortUploads(Exception e) {
        ThreadPoolExecutor startedExecutor;
        List<TusUploadRunnable> startedUploads;
        SaveState save;
        synchronized (startLock) {
            save = startedSave;
            startedExecutor = executor;
            startedUploads = copyThreadList();
        }
        stopUploads(startedExecutor, startedUploads);
        if (save != null && isMissingFiles(save)) {
            save.stopWaiting();
        }
        reportError(e);
    }

    /**
     * Checks whether files of an aborted {@link #save(boolean)} never arrive, so that its Assembly cannot finish.
     */
    private boolean isMissingFiles(SaveState save) {
        synchronized (completionLock) {
            if (incompleteUploads.isEmpty()) {
                return false;
            }
        }
        // All files may have arrived, if everything was sent and only the last response is missing.
        return save.failure.get() != null || uploadedBytes < uploadSize;
    }

    /**
     * Stops uploads. {@link #startLock} must not be held, because the uploads have locks of their own.
     */
    private void stopUploads(ThreadPoolExecutor startedExecutor, List<TusUploadRunnable> startedUploads) {
        if (startedExecutor == null) {
            return;
        }
        // The thread of an upload which ends takes the next one from the queue. So the last one is stopped first.
        Collections.reverse(startedUploads);
        for (TusUploadRunnable upload : startedUploads) {
            upload.setAborted();
        }
        for (Runnable queued : startedExecutor.shutdownNow()) {
            ((TusUploadRunnable) queued).closeFile();
            removeThreadFromList((TusUploadRunnable) queued);
        }
    }

    private void setFailure(Exception failure) {
        SaveState save = startedSave;
        if (save != null) {
            save.failure.compareAndSet(null, failure);
        }
    }

    private void reportError(Exception e) {
        // The listener is only set once uploads have been started.
        if (runnableAssemblyListener != null && isErrorReported.compareAndSet(false, true)) {
            runnableAssemblyListener.onError(e);
        }
    }

    /**
     * This method removes finished Threads from the ThreadList.
     *
     * @param tusUploadThread a Upload Thread instance
     */
    void removeThreadFromList(TusUploadRunnable tusUploadThread) {
        synchronized (threadList) {
            threadList.remove(tusUploadThread);
        }
    }

    /**
     * Ends the tracking of an upload, whose input is closed now.
     *
     * @param upload the upload
     * @return whether its input was opened for a file and not given by the customer
     */
    boolean removeFileUpload(TusUpload upload) {
        return fileUploads.remove(upload);
    }

    /**
     * Remembers that an input stream cannot be uploaded from its start any more.
     *
     * @param inputStream the input stream
     */
    void markAsRead(InputStream inputStream) {
        readStreams.add(inputStream);
    }

    /**
     * Removes the stored address of an input stream, because its random fingerprint is never used again.
     *
     * @param upload the upload which has ended
     */
    void removeStreamAddress(TusUpload upload) {
        if (upload.getFingerprint().startsWith("[\"stream\",") && tusClient.resumingEnabled()) {
            tusURLStore.remove(upload.getFingerprint());
        }
    }

    /**
     * Removes the stored upload addresses once all uploads are complete. Until then, they are needed in order not to
     * upload complete files again, if the Assembly is saved again after an error. Uploads which are still running from
     * an earlier save are ignored.
     *
     * @param upload the upload which is complete now
     */
    void uploadCompleted(TusUpload upload) {
        Set<String> completeFingerprints;
        synchronized (completionLock) {
            if (!incompleteUploads.remove(upload) || !incompleteUploads.isEmpty()) {
                return;
            }
            completeFingerprints = fingerprints;
        }
        if (tusClient.resumingEnabled()) {
            for (String fingerprint : completeFingerprints) {
                tusURLStore.remove(fingerprint);
            }
        }
    }

    /**
     * Updates the number of Bytes, which have been uploaded already.
     * Also triggers Upload finished if the uploads has been finished.
     *
     * @param uploadedBytes Number of bytes uploaded by the calling Thread.
     */
    protected synchronized void updateUploadProgress(long uploadedBytes) {
        this.uploadedBytes += uploadedBytes;
        runnableAssemblyListener.onFileUploadProgress(this.uploadedBytes, uploadSize);
    }

    /**
     * Takes a {@link LocalOperationException} from a running thread and stores it
     * in {@link #threadExceptions}.
     * Also stops the uploads and notifies the user.
     *
     * @param s Thread Name
     * @param e {@link LocalOperationException}
     */
    protected void threadThrowsLocalOperationException(String s, Exception e) {
        LocalOperationException failure = new LocalOperationException(e);
        this.threadExceptions.put(s, failure);
        setFailure(failure);
        abortUploads(e);
    }

    /**
     * /**
     * Takes a {@link RequestException} from a running thread and stores it in
     * {@link #threadExceptions}.
     * Also stops the uploads and notifies the user.
     *
     * @param s Thread Name
     * @param e {@link RequestException}
     */
    protected void threadThrowsRequestException(String s, Exception e) {
        RequestException failure = new RequestException(e);
        this.threadExceptions.put(s, failure);
        setFailure(failure);
        abortUploads(e);
    }

    /**
     * Returns the assembly ID generated on client side to allow early logging. Be
     * aware the Assembly ID will change if
     * you use the {@link Assembly#wipeAssemblyID()} method.
     *
     * @return {@link String}AssemblyID
     */
    public String getClientSideGeneratedAssemblyID() {
        return assemblyId;
    }

    /**
     * Derives a new AssemblyID from an UUIDv4, without assigning it to the current
     * assembly.
     *
     * @return {@link String} Assembly ID
     */
    protected String generateAssemblyID() {
        return UUID.randomUUID().toString().replaceAll("-", "");
    }

    /**
     * Wipes the client side generated Assembly-ID. As a result, the assembly id is
     * assigned by the API after upload.
     * In this case you cannot obtain the Assembly ID before receiving a server
     * response. As a result every Assembly ID
     * obtained by {@link Assembly#getClientSideGeneratedAssemblyID()} would be
     * invalid.
     */
    public void wipeAssemblyID() {
        this.assemblyId = "";
    }

    /**
     * Obtains the suffix of the upload url depending on if a custom or client side
     * assembly ID has been set.
     *
     * @return upload url suffix
     */
    protected String obtainUploadUrlSuffix() {
        if (assemblyId == null || assemblyId.isEmpty()) {
            return "/assemblies";
        } else {
            return "/assemblies/" + assemblyId;
        }
    }

    /**
     * State of one {@link #save(boolean)} with resumable uploads.
     */
    private static class SaveState {
        // The uploads were aborted before they started.
        private volatile boolean isAborted = false;
        // Files never arrive, so that the Assembly cannot finish.
        private volatile boolean isMissingFiles = false;
        // The error which has ended the uploads, or null.
        private final AtomicReference<Exception> failure = new AtomicReference<Exception>();
        private volatile EventsourceRunnable eventsource;

        /**
         * Stops waiting for an Assembly whose files never arrive. The server would only report a timeout much later.
         */
        void stopWaiting() {
            isMissingFiles = true;
            if (eventsource != null) {
                eventsource.abort();
            }
        }
    }
}

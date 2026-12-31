package com.transloadit.sdk.integration;

import com.transloadit.sdk.Assembly;
import com.transloadit.sdk.Template;
import com.transloadit.sdk.Transloadit;
import com.transloadit.sdk.response.AssemblyResponse;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.InputStream;
import org.json.JSONArray;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public class AssemblyIntegrationTest {

    @Test
    void createAssemblyAndWaitForCompletion() throws Exception {
        String key = System.getenv("TRANSLOADIT_KEY");
        String secret = System.getenv("TRANSLOADIT_SECRET");
        Assumptions.assumeTrue(key != null && !key.trim().isEmpty(), "TRANSLOADIT_KEY env var required");
        Assumptions.assumeTrue(secret != null && !secret.trim().isEmpty(), "TRANSLOADIT_SECRET env var required");

        Transloadit client = new Transloadit(key, secret);
        Assembly assembly = client.newAssembly();

        Map<String, Object> importStep = new HashMap<>();
        importStep.put("url", "https://demos.transloadit.com/inputs/chameleon.jpg");
        assembly.addStep("import", "/http/import", importStep);

        Map<String, Object> resizeStep = new HashMap<>();
        resizeStep.put("use", "import");
        resizeStep.put("width", 32);
        resizeStep.put("height", 32);
        assembly.addStep("resize", "/image/resize", resizeStep);

        AssemblyResponse response = assembly.save(false);
        String assemblyId = response.getId();

        long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(5);
        while (!response.isFinished() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5000);
            response = client.getAssembly(assemblyId);
        }

        Assertions.assertTrue(response.isFinished(), "Assembly did not finish in time");
        Assertions.assertEquals("ASSEMBLY_COMPLETED", response.json().optString("ok"));

        JSONArray stepResult = response.getStepResult("resize");
        Assertions.assertNotNull(stepResult, "resize step result missing");
        Assertions.assertTrue(stepResult.length() > 0, "resize step result empty");
    }

    @Test
    void directUploadOriginalStepProducesResult() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("JAVA_SDK_E2E")), "set JAVA_SDK_E2E=1 to run");

        String key = System.getenv("TRANSLOADIT_KEY");
        String secret = System.getenv("TRANSLOADIT_SECRET");
        Assumptions.assumeTrue(key != null && !key.trim().isEmpty(), "TRANSLOADIT_KEY env var required");
        Assumptions.assumeTrue(secret != null && !secret.trim().isEmpty(), "TRANSLOADIT_SECRET env var required");

        File upload = File.createTempFile("java-sdk-smartcdn", ".bin");
        try (java.io.InputStream in = AssemblyIntegrationTest.class.getResourceAsStream("/chameleon.jpg");
             FileOutputStream fos = new FileOutputStream(upload)) {
            if (in == null) {
                Assertions.fail("Embedded chameleon.jpg fixture missing");
            }
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                fos.write(buffer, 0, read);
            }
            long targetSize = 32L * 1024L * 1024L;
            long current = upload.length();
            if (current < targetSize) {
                byte[] padding = new byte[8192];
                while (current < targetSize) {
                    long remaining = targetSize - current;
                    int toWrite = (int) Math.min(padding.length, remaining);
                    fos.write(padding, 0, toWrite);
                    current += toWrite;
                }
            }
        }

        Transloadit client = new Transloadit(key, secret);
        Assembly assembly = client.newAssembly();
        try {
            assembly.addFile(upload, "image");

        Map<String, Object> resize = new HashMap<>();
        resize.put("use", ":original");
        resize.put("width", 32);
        resize.put("height", 32);
        resize.put("resize_strategy", "fit");
        resize.put("format", "jpg");
        resize.put("result", true);
        assembly.addStep("resize", "/image/resize", resize);

        AssemblyResponse response = assembly.save(true);
        String assemblyId = response.getId();

        long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(5);
        while (!response.isFinished() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5000);
            response = client.getAssembly(assemblyId);
        }

        Assertions.assertTrue(response.isFinished(), "Assembly did not finish in time: " + assemblyId);
        String ok = response.json().optString("ok");
        if (!"ASSEMBLY_COMPLETED".equals(ok)) {
            Assertions.fail("Assembly " + assemblyId + " finished with status=" + ok + " payload=" + response.json());
        }

        JSONArray resizeResult = response.getStepResult("resize");
        if (resizeResult == null) {
            Assertions.fail("resize step result missing for assembly " + assemblyId + " payload=" + response.json());
        }
        Assertions.assertTrue(resizeResult.length() > 0, "resize step result empty for assembly " + assemblyId);
        } finally {
            upload.delete();
        }
    }

    /**
     * Without tus, the API would answer with a redirect if the Template contains a redirect_url. This also checks that
     * the API accepts an input stream of unknown length as a file.
     */
    @Test
    void createAssemblyWithRedirectUrlInTemplate() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("JAVA_SDK_E2E")), "set JAVA_SDK_E2E=1 to run");

        String key = System.getenv("TRANSLOADIT_KEY");
        String secret = System.getenv("TRANSLOADIT_SECRET");
        Assumptions.assumeTrue(key != null && !key.trim().isEmpty(), "TRANSLOADIT_KEY env var required");
        Assumptions.assumeTrue(secret != null && !secret.trim().isEmpty(), "TRANSLOADIT_SECRET env var required");

        Transloadit client = new Transloadit(key, secret);
        Map<String, Object> resize = new HashMap<>();
        resize.put("use", ":original");
        resize.put("width", 32);
        resize.put("height", 32);
        resize.put("result", true);
        Template template = client.newTemplate("java-sdk-test-" + UUID.randomUUID());
        template.addStep("resize", "/image/resize", resize);
        template.addOption("redirect_url", "https://example.com/");
        String templateId = template.save().json().getString("id");

        // Deletes the Template in any case, without hiding an error of the test.
        try (AutoCloseable cleanup = () -> Assertions.assertEquals(200, client.deleteTemplate(templateId).status());
             InputStream image = AssemblyIntegrationTest.class.getResourceAsStream("/chameleon.jpg")) {
            Assertions.assertEquals("https://example.com/", client.getTemplate(templateId).json()
                    .getJSONObject("content").getString("redirect_url"));
            Assembly assembly = client.newAssembly();
            assembly.addOption("template_id", templateId);
            assembly.addFile(new FilterInputStream(image) {
                @Override
                public int available() {
                    return 0;
                }
            }, "image");

            AssemblyResponse response = assembly.save(false);
            Assertions.assertEquals(200, response.status());
            String assemblyId = response.getId();
            long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(5);
            while (!response.isFinished() && System.currentTimeMillis() < deadline) {
                Thread.sleep(2000);
                response = client.getAssembly(assemblyId);
            }
            Assertions.assertTrue(response.isCompleted(), "Assembly " + assemblyId + " did not complete");
            Assertions.assertEquals(1, response.getStepResult("resize").length());
        }
    }
}

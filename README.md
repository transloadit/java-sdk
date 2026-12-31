[![Tests](https://github.com/transloadit/java-sdk/actions/workflows/tests.yml/badge.svg?branch=main)](https://github.com/transloadit/java-sdk/actions/workflows/tests.yml)

## java-sdk

A **Java** Integration for [Transloadit](https://transloadit.com)'s file uploading and encoding service

## Intro

[Transloadit](https://transloadit.com) is a service that helps you handle file uploads, resize, crop and watermark your images, make GIFs, transcode your videos, extract thumbnails, generate audio waveforms, and so much more. In short, [Transloadit](https://transloadit.com) is the Swiss Army Knife for your files.

This is a **Java** SDK to make it easy to talk to the [Transloadit](https://transloadit.com) REST API.

## Install

The JARs can be downloaded manually from [Maven Central Search](https://search.maven.org/artifact/com.transloadit.sdk/transloadit),
or can be installed from the Maven repository.

Existing users should take note of the [JCenter shutdown](https://jfrog.com/blog/into-the-sunset-bintray-jcenter-gocenter-and-chartcenter/) and update their build files to receive the most recent versions.

**Gradle:**

```groovy
implementation 'com.transloadit.sdk:transloadit:2.6.0'
```

**Maven:**

```xml
<dependency>
  <groupId>com.transloadit.sdk</groupId>
  <artifactId>transloadit</artifactId>
  <version>2.6.0</version>
</dependency>
```

## Usage

All interactions with the SDK begin with the `com.transloadit.sdk.Transloadit` class.

### Authentication

The SDK supports two methods of authentication:

#### 1. Using API Key and Secret

This is the traditional method where you provide both your API key and secret:

```java
Transloadit transloadit = new Transloadit("YOUR_TRANSLOADIT_KEY", System.getenv("TRANSLOADIT_SECRET"));
```

#### 2. Using External Signature Provider (Since v2.1.0)

For enhanced security in client applications, you can provide signatures from an external source (like your backend server) instead of including the secret in your application.

Your `SignatureProvider` gets the parameters as text. Let your backend check who is asking and what they may upload, sign exactly this text, and return the signature:

```java
import com.transloadit.sdk.SignatureProvider;
import com.transloadit.sdk.Transloadit;

public final class SignedClient {
  private SignedClient() {}

  public static Transloadit create(String authKey, SignatureProvider approvedSignatures) {
    return new Transloadit(authKey, approvedSignatures);
  }
}
```

This approach is particularly useful for:

- Mobile applications (Android, JavaFX) where you don't want to ship secrets
- Client-side applications that need to maintain security
- Scenarios where you want centralized control over request authorization

### Create an Assembly

To create an assembly, you use the `newAssembly` method.

```java
import com.transloadit.sdk.Assembly;
import com.transloadit.sdk.Transloadit;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.AssemblyResponse;
import java.io.File;
import java.util.HashMap;
import java.util.Map;

public class Main {

  public static void main(String[] args) {
    Transloadit transloadit = new Transloadit("YOUR_TRANSLOADIT_KEY", System.getenv("TRANSLOADIT_SECRET"));

    Assembly assembly = transloadit.newAssembly();

    Map<String, Object> stepOptions = new HashMap<>();
    stepOptions.put("width", 75);
    stepOptions.put("height", 75);
    assembly.addStep("resize", "/image/resize", stepOptions);

    assembly.addFile(new File("PATH/TO/FILE.jpg"));
    // you can skip this part if you don't want to wait till the
    // assembly is complete
    assembly.setShouldWaitForCompletion(true);
    try {
      AssemblyResponse response = assembly.save();
      if (response.json().has("error")) throw new IllegalStateException(response.json().getString("error"));

      System.out.println(response.getId());
      System.out.println(response.getUrl());
      System.out.println(response.json());
    } catch (RequestException | LocalOperationException e) {
      System.err.println("Request failed.");
      System.exit(1);
    }
  }
}
```

### Get an Assembly

The method, `getAssembly`, retrieves the JSON status of an assembly identified by the given `assembly_Id`.

```java
import com.transloadit.sdk.Transloadit;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.AssemblyResponse;

public class Main {

  public static void main(String[] args) {
    Transloadit transloadit = new Transloadit("YOUR_TRANSLOADIT_KEY", System.getenv("TRANSLOADIT_SECRET"));

    try {
      AssemblyResponse response = transloadit.getAssembly("ASSEMBLY_ID");
      if (response.json().has("error")) throw new IllegalStateException(response.json().getString("error"));

      System.out.println(response.getUrl());
      System.out.println(response.json());
    } catch (RequestException | LocalOperationException e) {
      System.err.println("Request failed.");
      System.exit(1);
    }
  }
}
```

You may also get an assembly by url with the `getAssemblyByUrl` method.

```java
    AssemblyResponse response = transloadit.getAssemblyByUrl("ASSEMBLY_URL");
    if (response.json().has("error")) throw new IllegalStateException(response.json().getString("error"));
```

### Cancel an Assembly

To cancel an executing assembly, you use the `cancelAssembly` method, passing the full Assembly URL as a parameter.

```java
import com.transloadit.sdk.Transloadit;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.AssemblyResponse;

public class Main {

  public static void main(String[] args) {
    Transloadit transloadit = new Transloadit("YOUR_TRANSLOADIT_KEY", System.getenv("TRANSLOADIT_SECRET"));

    try {
      AssemblyResponse response = transloadit.cancelAssembly("ASSEMBLY_URL");
      if (response.json().has("error")) throw new IllegalStateException(response.json().getString("error"));

      System.out.println(response.isCanceled()); // true when cancellation succeeded
    } catch (RequestException | LocalOperationException e) {
      System.err.println("Request failed.");
      System.exit(1);
    }
  }
}
```

### List Assemblies

The method, `listAssemblies`, retrieves an array of assemblies according to the given `options`. Valid `options` can be `page`,
`pagesize`, `type`, `fromdate` and `todate`. Please consult the [Transloadit API docs](https://transloadit.com/docs/api/assemblies-get/)
for details.

```java
import com.transloadit.sdk.Transloadit;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.ListResponse;
import java.util.HashMap;
import java.util.Map;

public class Main {

  public static void main(String[] args) {
    Transloadit transloadit = new Transloadit("YOUR_TRANSLOADIT_KEY", System.getenv("TRANSLOADIT_SECRET"));

    try {
      Map<String, Object> options = new HashMap<>();
      options.put("pagesize", 10);
      ListResponse response = transloadit.listAssemblies(options);
      if (response.json().has("error")) throw new IllegalStateException(response.json().getString("error"));

      System.out.println(response.size()); // number of assemblies on the list.
      System.out.println(response.getItems()); // returns an iterable json array
    } catch (RequestException | LocalOperationException e) {
      System.err.println("Request failed.");
      System.exit(1);
    }
  }
}
```

### Create a Template

To create a new template, you use the `newTemplate` method, passing the template name as a parameter.

```java
import com.transloadit.sdk.Template;
import com.transloadit.sdk.Transloadit;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.Response;
import java.util.HashMap;
import java.util.Map;

public class Main {

  public static void main(String[] args) {
    Transloadit transloadit = new Transloadit("YOUR_TRANSLOADIT_KEY", System.getenv("TRANSLOADIT_SECRET"));

    Template template = transloadit.newTemplate("MY_TEMPLATE_NAME");

    Map<String, Object> resizeOptions = new HashMap<>();
    resizeOptions.put("width", 75);
    resizeOptions.put("height", 75);

    Map<String, Object> optimizeOptions = new HashMap<>();
    optimizeOptions.put("use", ":original");

    template.addStep("resize", "/image/resize", resizeOptions);
    template.addStep("optimize", "/image/optimize", optimizeOptions);

    try {
      Response response = template.save();
      if (response.json().has("error")) throw new IllegalStateException(response.json().getString("error"));

      System.out.println(response.json());
      System.out.println(response.json().getString("id")); // gets the Template ID.
    } catch (RequestException | LocalOperationException e) {
      System.err.println("Request failed.");
      System.exit(1);
    }
  }
}
```

### Update a Template

To update a template, you use the `updateTemplate` method, passing the Template ID and options to update as a parameters.

```java
import com.transloadit.sdk.Steps;
import com.transloadit.sdk.Transloadit;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.Response;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

public class Main {

  public static void main(String[] args) {
    Transloadit transloadit = new Transloadit("YOUR_TRANSLOADIT_KEY", System.getenv("TRANSLOADIT_SECRET"));

    Steps steps = new Steps();

    Map<String, Object> stepOptions = new HashMap<>();
    stepOptions.put("width", 150);
    stepOptions.put("height", 150);
    steps.addStep("resize", "/image/resize", stepOptions);

    Map<String, Object> instructions = new HashMap<>();
    instructions.put("steps", steps.toMap());

    Map<String, Object> templateOptions = new HashMap<>();
    templateOptions.put("template", new JSONObject(instructions).toString());
    templateOptions.put("name", "MY_NEW_TEMPLATE_NAME");

    try {
      Response response = transloadit.updateTemplate("TEMPLATE_ID", templateOptions);
      if (response.json().has("error")) throw new IllegalStateException(response.json().getString("error"));
    } catch (RequestException | LocalOperationException e) {
      System.err.println("Request failed.");
      System.exit(1);
    }
  }
}
```

### Delete a Template

To delete a template, you use the `deleteTemplate` method, passing the Template ID as a parameter.

```java
import com.transloadit.sdk.Transloadit;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.Response;
import java.util.HashMap;

public class Main {

  public static void main(String[] args) {
    Transloadit transloadit = new Transloadit("YOUR_TRANSLOADIT_KEY", System.getenv("TRANSLOADIT_SECRET"));

    try {
      Response response = transloadit.deleteTemplate("TEMPLATE_ID");
      if (response.json().has("error")) throw new IllegalStateException(response.json().getString("error"));
    } catch (RequestException | LocalOperationException e) {
      System.err.println("Request failed.");
      System.exit(1);
    }
  }
}
```

### List Templates

To get a list of all templates under your account, you use the `listTemplates` method.

```java
import com.transloadit.sdk.Transloadit;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.ListResponse;

public class Main {

  public static void main(String[] args) {
    Transloadit transloadit = new Transloadit("YOUR_TRANSLOADIT_KEY", System.getenv("TRANSLOADIT_SECRET"));

    try {
      ListResponse response = transloadit.listTemplates();
      if (response.json().has("error")) throw new IllegalStateException(response.json().getString("error"));

      System.out.println(response.size()); // number of assemblies on the list.
      System.out.println(response.getItems()); // returns an iterable json array
    } catch (RequestException | LocalOperationException e) {
      System.err.println("Request failed.");
      System.exit(1);
    }
  }
}
```

### Get a template

To get a particular template, you use the `getTemplate` method, passing the Template ID as a parameter.

```java
import com.transloadit.sdk.Transloadit;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.Response;

public class Main {

  public static void main(String[] args) {
    Transloadit transloadit = new Transloadit("YOUR_TRANSLOADIT_KEY", System.getenv("TRANSLOADIT_SECRET"));

    try {
      Response response = transloadit.getTemplate("TEMPLATE_ID");
      if (response.json().has("error")) throw new IllegalStateException(response.json().getString("error"));
      System.out.println(response.json());
    } catch (RequestException | LocalOperationException e) {
      System.err.println("Request failed.");
      System.exit(1);
    }
  }
}
```

### Get bill

To get your account billing details for a particular month, you use the `getBill` method, passing the month and year as parameters.

```java
import com.transloadit.sdk.Transloadit;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.Response;

public class Main {

  public static void main(String[] args) {
    Transloadit transloadit = new Transloadit("YOUR_TRANSLOADIT_KEY", System.getenv("TRANSLOADIT_SECRET"));

    try {
      Response response = transloadit.getBill(3, 2017);
      if (response.json().has("error")) throw new IllegalStateException(response.json().getString("error"));

      System.out.println(response.json());
    } catch (RequestException | LocalOperationException e) {
      System.err.println("Request failed.");
      System.exit(1);
    }
  }
}
```

## Example

For fully working examples take a look at [/examples](https://github.com/transloadit/java-sdk/tree/main/examples).

## Development

Use the provided Docker tooling to run the test suite without installing Java locally:

```bash
./scripts/test-in-docker.sh
```

The script builds a tiny `eclipse-temurin:17-jdk` based image, mounts the repository in the container, and caches Gradle downloads inside `.gradle-docker/` so follow-up runs stay fast. Pass additional Gradle arguments after the script name if you need something other than `test`.

## Documentation

See [Javadoc](https://javadoc.io/doc/com.transloadit.sdk/transloadit) for full API documentation.

## License

[The MIT License](LICENSE).

## Verfication

Releases can be verified with our GPG Release Signing Key:

`User ID: Transloadit Release Signing Key <keys@transloadit.com>`

`Fingerprint: 2F4F F0E1 8659 76C6 5B73 782B ECBD 0B65 8705 AE5A`

Or download it from [keys.openpgp.org](https://keys.openpgp.org/vks/v1/by-fingerprint/2F4FF0E1865976C65B73782BECBD0B658705AE5A)

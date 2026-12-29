# CDEvents plugin for Jenkins

[![plugin](https://img.shields.io/jenkins/plugin/v/cdevents.svg)](https://plugins.jenkins.io/cdevents) [![release](https://img.shields.io/github/release/jenkinsci/cdevents-plugin.svg)](https://github.com/jenkinsci/cdevents-plugin/releases/latest) [![installs](https://img.shields.io/jenkins/plugin/i/cdevents.svg)](https://plugins.jenkins.io/cdevents)

<img src="https://github.com/cdfoundation/artwork/blob/main/cdevents/horizontal/color/cdevents_horizontal-color.png" alt="CDEvents" width="200"/>

## Introduction

The [CDEvents](https://cdevents.dev/) Plugin for Jenkins allows interoperability between different CI/CD tools by
adopting core CDF project specification for events called CDEvents based off the industry-standard CloudEvents.

By using this plugin in your workflows, you can emit and consume CDEvents for various events in Jenkins relating to
Jenkins objects (jobs, projects, queues, stages etc). It will also provide a series of sinks that end users can
configure such as Http, Kinesis, SQS etc.

The standardization of events by adopting CDEvents will make it easier to interoperate systems without having to write
adapters.

## Installing and configuring the plugin

1. In root of the project run the command "mvn compile hpi:run" in your terminal.
   ![Plugin Installation](./images/plugin_installation/Step1.png)

2. Open your browser and navigate to http://localhost:8080/jenkins.
   ![Plugin Installation](images/plugin_installation/Step2.png)

3. Go to "Manage Jenkins".

4. Click on "Plugins".

5. Click on "Advanced Settings".

6. Set the field 'Server' to the appropriate proxy. Ex. "http.proxy.myproxy.com".

7. Set the field 'Port' to "8000".
   ![Plugin Installation](images/plugin_installation/Step7.png)

8. Select the 'Advanced' drop down setting in the 'HTTP Proxy Configuration' section.

9. Set the field 'Test URL' to "http://www.google.com".
   ![Plugin Installation](images/plugin_installation/Step9.png)

10. Select 'Validate Proxy'.

11. Select 'Submit'.

12. In the left hand selection pane select 'Available plugins'.

13. Wait for your console to display that a connection has been made. It should display a message stating something like "Performed the action check updates server successfully at the attempt #1". You may have to wait and refresh your browser page multiple times.
   ![Plugin Installation](images/plugin_installation/Step13.png)

14. Return to the 'Available plugins' page and look for "pipeline" in the search bar.

15. Check the 'install' box for the first returned response. The descriptions should say something like "A suite of plugins that lets you orchestrate automation, simple or complex..."
   ![Plugin Installation](images/plugin_installation/Step15.png)

16. Select 'Download now and install after restart'.

17. Wait for the download to complete. All steps should report 'Downloaded Successfully'.
   ![Plugin Installation](images/plugin_installation/Step17.png)

18. In your terminal restart your instance (ctrl+C).

19. Rerun the command "mvn compile hpi:run".

20. Return to Jenkins in your browser and select 'Dashboard' in the path listed at the top pane of the Jenkins window.

21. In the left hand selection pane select 'New Item'.

22. Give the item a name. Ex. "myFirstPipeline".

23. Select the 'Pipeline' option below- the search box.

24. Select 'OK'.
   ![Plugin Installation](images/plugin_installation/Step24.png)

25. Scroll to the bottom of the page so that you are in the Pipeline section of the page.

26. In the dropdown option on the right hand side of the 'Script' pane under 'Pipeline' select 'Hello World'.
   ![Plugin Installation](images/plugin_installation/Step26.png)

27. Select 'Save'.

28. Select 'Dashboard' in the path listed at the top pane of the Jenkins window.

29. In the left hand pane of the window select 'Manage Jenkins'.

30. Select 'System'.

31. Look for the 'CD Events Plugin' section of the page and select 'Syslog'.
   ![Plugin Installation](images/plugin_installation/Step31.png)

32. Select 'Save'.

33. In the left hand pane of the window select 'Build Now'.

34. Your pipeline should build successfully.
   ![Plugin Installation](images/plugin_installation/Step34.png)

   > **Note**  
   > For more information on installing plugins,
   see [Installing a plugin](https://www.jenkins.io/doc/book/managing/plugins/#installing-a-plugin)

### CDEvents Sink Types

|                                              | Sink Type | Description                                                                                                                                      |
|----------------------------------------------|-----------|--------------------------------------------------------------------------------------------------------------------------------------------------|
| ![Syslog](images/plugin-config-syslog.png)   | Syslog    | Use `SysLog` when testing the plugin. The CDEvents will be written to the System Logger to view the events being captured by the plugin.         |
| ![Kinesis](images/plugin-config-kinesis.png) | Kinesis   | Use `Kinesis` to send the CDEvents to an [AWS Kinesis](https://aws.amazon.com/kinesis/) Data Stream to capture, process, and store the CDEvents. |
| ![HTTP](images/plugin-config-http.png)       | HTTP      | Use `HTTP` to send the CDEvents to an HTTPEndpoint.                                                                                              |

### Event size limits

All sinks use compact structured JSON. The plugin limits each encoded CloudEvent to 256 KiB,
reserving 16 KiB for envelope attributes. If the event data exceeds its budget after JSON escaping,
the plugin retries with the original context and subject, including the outcome, and replaces
optional data with a truncation marker. Step events also retain their stage name and URL.
The HTTP sink sends the encoded bytes directly.

| Data | Limit |
| --- | --- |
| Individual build parameter value | 4 KiB UTF-8 |
| Build parameters | 32 KiB JSON, omitting remaining entries when full |
| Step arguments | 16 KiB JSON, up to eight nesting levels |
| Error message | 8 KiB UTF-8 |
| Other text fields | 4 KiB UTF-8 per field, up to eight queue causes |

Queue events read at most eight entries from Jenkins cause counts, including repetitions.
The plugin limits remote notes, user IDs and upstream project names before formatting.
Other causes emit only their class name. Pipeline start events omit the final status and
use zero duration even when delivered after completion. Pipeline finish events use the
current result for failure details and never look up earlier builds.

The plugin checks the parameter count before asking Jenkins to filter the list. It omits
all parameters above 1,024 entries. For smaller lists it reads only the non-sensitive
string and boolean values returned by Jenkins after filtering. It skips other
parameter types, leaves variable references literal, and never builds the full environment.
SCM fields come from the retained `GIT_URL`, `GIT_BRANCH` and `GIT_COMMIT` parameters when present.

Step arguments preserve simple scalar and container values. Byte arrays use Base64 strings
and character arrays use JSON strings. Unsupported objects become `[omitted]`, and oversized
or deeply nested argument maps become `{"truncated":true}`. Overlong source URLs use `jenkins/` to avoid invalid partial URIs.

When branches join, the plugin checks up to eight parents in reverse graph order. It uses
the first parent with a log action, or the first with arguments if none has a log action.
Arguments and log text always come from the same parent. Each event reads at most one snapshot.
A finished step with no error action reports success.

For completed steps, `customData.log` can contain up to 64 KiB of UTF-8 text, including the
`[truncated]` marker for longer logs. The reader examines up to 64 KiB before the cut to find
Jenkins console annotations. It drops a partial annotation only if both markers are visible.
The complete log stays in Jenkins.

Before opening a step snapshot, the plugin checks the size of the log index because
`FileLogStorage` scans the index even for a small tail. The event omits the log if the
index is missing, unreadable, not a regular file or larger than 128 KiB at the time of
the check. Jenkins can still append to the index during the read.

Up to four step events per controller can carry logs at the same time, including while the sink
sends them. Additional events proceed immediately without log text. The plugin also skips log
text when the storage backend lacks the streaming Jenkins Pipeline `FileLogStorage` implementation,
when the log exceeds its snapshot size during a read, or when a read fails. This includes older
`workflow-api` versions that load the full step into memory. Storage is resolved only when a
Pipeline starts running or resumes. After completion, delayed events omit log text so they
cannot reopen the closed build's log storage.

The HTTP sink logs the response status only. It sets HTTP parser limits of 8 KiB per line
and 64 headers. If a proxy refuses an HTTPS tunnel, it discards the error body and closes
the connection before the client can buffer the body. Each request allows 3 seconds to acquire a connection,
3 seconds to connect and 10 seconds of socket read inactivity. A 15-second total deadline
limits the delivery worker's wait, including DNS and response headers that keep arriving.
The plugin cancels the request and aborts the connection on timeout. A separate HTTP pool
limits network work to four threads and four waiting requests carrying encoded payloads.
If all slots are occupied, the sink fails fast. A blocking DNS lookup may continue in
that pool after cancellation. Select Syslog to send events to the system logger.

When using a custom Kinesis endpoint, the region is used for signing. A missing optional
AWS SDK fails the delivery and leaves the worker available for the next event.

### Asynchronous delivery

Delivery is best effort. Each controller uses four dedicated daemon workers with a total of 256
waiting slots. Pipeline start and finish events have their own worker and queue so a burst of
step events cannot fill their queue.

| Queue | Events | Workers | Waiting slots |
| --- | --- | ---: | ---: |
| `runs` | Pipeline started and finished | 1 | 64 |
| `events` | Queue entry, step started and step finished | 3 | 192 |

Waiting tasks hold only weak references to the run, queue item or flow node. They do not
hold the build listener. At dequeue time the worker drops events that have waited at least
60 seconds or whose source has been garbage collected. Each drop
completes the future exceptionally. A running worker may hold its source until delivery ends.

When a queue fills, the plugin reclaims expired, cancelled and collected entries before
admitting new work. If it remains full, the new event's future fails immediately.
It never waits for a queue slot or sends an event on the Jenkins callback thread. Delivery order
across queues is not guaranteed. Stopping the plugin cancels pending work and interrupts workers.

Administrators can inspect the per-queue counters in the Jenkins Script Console with
`println io.jenkins.plugins.cdevents.listeners.FutureRunner.statistics()`. Each snapshot includes
active workers, queued tasks and cumulative counts since plugin startup. The counters track
full or stopped queues (`rejected`), delivery failures (`failed`), stale events (`expired`)
and reclaimed sources (`collected`).
Warnings include these counts on the first occurrence and at powers of two to limit log volume.

## Changelog

* For recent versions, see [GitHub Releases](https://github.com/jenkinsci/cdevents-plugin/releases)

## Contributing

See [CONTRIBUTING.md](./CONTRIBUTING.md) for the contribution guidelines.

## License

* Plugin source and documentation - [Apache 2.0](https://opensource.org/license/apache-2-0/)

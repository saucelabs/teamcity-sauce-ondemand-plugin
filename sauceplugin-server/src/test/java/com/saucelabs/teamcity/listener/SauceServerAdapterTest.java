package com.saucelabs.teamcity.listener;

import com.saucelabs.teamcity.Constants;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jetbrains.buildServer.StatusDescriptor;
import jetbrains.buildServer.messages.Status;
import jetbrains.buildServer.serverSide.SBuildFeatureDescriptor;
import jetbrains.buildServer.serverSide.SBuildServer;
import jetbrains.buildServer.serverSide.SBuildType;
import jetbrains.buildServer.serverSide.SRunningBuild;
import jetbrains.buildServer.serverSide.buildLog.BuildLog;
import jetbrains.buildServer.serverSide.buildLog.LogMessage;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.saucelabs.teamcity.TeamCityStubs.stub;

/**
 * Finishes a build that reported a Sauce session in its log, with a local HTTP server standing in for the Sauce API,
 * and checks the update the plugin sends to Sauce Labs.
 */
public class SauceServerAdapterTest {

    private static final String API_URL_PROPERTY = "saucerest-java.base_api_url";

    // The only account the fake Sauce API accepts, like the real one rejecting any other username and access key
    private static final String SAUCE_AUTHORIZATION = "Basic "
            + Base64.getEncoder().encodeToString("sauce-user:fake-access-key".getBytes(StandardCharsets.UTF_8));

    private HttpServer server;
    private final List<String> requests = new ArrayList<String>();
    private final List<String> bodies = new ArrayList<String>();
    // Jobs the fake Sauce API answers 404 for
    private final Set<String> missingJobs = new HashSet<String>();

    @BeforeMethod
    public void beforeEach() throws IOException {
        requests.clear();
        bodies.clear();
        missingJobs.clear();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::answer);
        server.start();
        System.setProperty(API_URL_PROPERTY, "http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    @AfterMethod(alwaysRun = true)
    public void afterEach() {
        server.stop(0);
        System.clearProperty(API_URL_PROPERTY);
    }

    @Test
    public void testUpdatesTheSauceJobWithTheCredentialsTeamCityResolvedForTheBuild() {
        // INT-760: one Sauce account per agent. The build configuration holds references that only resolve per
        // build (the access key from each agent's environment); sent as typed, Sauce rejects them.
        Map<String, String> configured = new HashMap<String, String>();
        configured.put(Constants.SAUCE_USER_ID_KEY, "%teamcity.agent.name%");
        configured.put(Constants.SAUCE_PLUGIN_ACCESS_KEY, "%env.SAUCE_ACCESS_KEY%");
        configured.put(Constants.SAUCE_PLUGIN_DATA_CENTER, "US");
        Map<String, String> resolved = new HashMap<String, String>();
        resolved.put(Constants.SAUCE_USER_ID_KEY, "sauce-user");
        resolved.put(Constants.SAUCE_PLUGIN_ACCESS_KEY, "fake-access-key");
        resolved.put(Constants.SAUCE_PLUGIN_DATA_CENTER, "US");

        new SauceServerAdapter(stub(SBuildServer.class, Collections.emptyMap()))
                .buildFinished(finishedBuild(configured, resolved, "SauceOnDemandSessionID=job-1 job-name=login test"));

        Assert.assertEquals(requests, Collections.singletonList("PUT /rest/v1/sauce-user/jobs/job-1 -> 200"));
        Assert.assertTrue(bodies.get(0).contains("\"build\":\"Project_Build1\""), bodies.get(0));
        Assert.assertTrue(bodies.get(0).contains("\"passed\":true"), bodies.get(0));
    }

    @Test
    public void testKeepsUpdatingTheBuildsOtherJobsWhenOneUpdateFails() {
        Map<String, String> settings = new HashMap<String, String>();
        settings.put(Constants.SAUCE_USER_ID_KEY, "sauce-user");
        settings.put(Constants.SAUCE_PLUGIN_ACCESS_KEY, "fake-access-key");
        settings.put(Constants.SAUCE_PLUGIN_DATA_CENTER, "US");
        // e.g. the job was deleted, or belongs to another Sauce account
        missingJobs.add("job-1");

        new SauceServerAdapter(stub(SBuildServer.class, Collections.emptyMap()))
                .buildFinished(finishedBuild(settings, settings,
                        "SauceOnDemandSessionID=job-1 job-name=login test",
                        "SauceOnDemandSessionID=job-2 job-name=checkout test"));

        Assert.assertEquals(requests, Arrays.asList(
                "PUT /rest/v1/sauce-user/jobs/job-1 -> 404",
                "PUT /rest/v1/sauce-user/jobs/job-2 -> 200"));
    }

    private SRunningBuild finishedBuild(Map<String, String> configured, Map<String, String> resolved, String... logLines) {
        Map<String, Object> buildType = new HashMap<String, Object>();
        buildType.put("getBuildFeatures", Collections.singletonList(feature(configured)));

        List<LogMessage> log = new ArrayList<LogMessage>();
        for (String logLine : logLines) {
            log.add(new LogMessage(logLine, Status.NORMAL, new Date(), null, false, 0));
        }
        Map<String, Object> buildLog = new HashMap<String, Object>();
        buildLog.put("getMessagesIterator", log.iterator());

        Map<String, Object> build = new HashMap<String, Object>();
        build.put("getBuildType", stub(SBuildType.class, buildType));
        build.put("getBuildFeaturesOfType", Collections.singletonList(feature(resolved)));
        build.put("getBuildLog", stub(BuildLog.class, buildLog));
        build.put("getAgentName", "sauce-user");
        build.put("getBuildTypeExternalId", "Project_Build");
        build.put("getBuildNumber", "1");
        build.put("getStatusDescriptor", new StatusDescriptor(Status.NORMAL, "Success"));
        return stub(SRunningBuild.class, build);
    }

    private static SBuildFeatureDescriptor feature(Map<String, String> parameters) {
        Map<String, Object> feature = new HashMap<String, Object>();
        feature.put("getType", Constants.BUILD_FEATURE_TYPE);
        feature.put("getParameters", parameters);
        return stub(SBuildFeatureDescriptor.class, feature);
    }

    private void answer(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        int status = SAUCE_AUTHORIZATION.equals(exchange.getRequestHeaders().getFirst("Authorization")) ? 200 : 401;
        if (status == 200 && missingJobs.contains(path.substring(path.lastIndexOf('/') + 1))) {
            status = 404;
        }
        requests.add(exchange.getRequestMethod() + " " + path + " -> " + status);
        bodies.add(read(exchange.getRequestBody()));
        byte[] bytes = (status == 200 ? "{\"id\":\"job-1\",\"build\":\"Project_Build1\"}" : "{\"message\":\"error\"}")
                .getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (int n; (n = in.read(buffer)) != -1; ) {
            out.write(buffer, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}

package com.alexis.payment;

import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.HttpClientProvider;
import com.azure.core.http.HttpRequest;
import com.azure.core.util.Context;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ServiceLoader;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The HTTP stack azure-identity uses to call Entra ID is the JDK java.net.http client
 * (azure-core-http-jdk-httpclient), azure-core-http-netty being excluded in pom.xml. azure-core picks the provider
 * through ServiceLoader: a second provider back on the classpath (e.g. Netty pulled again by an Azure SDK bump) would
 * make the choice implicit, hence the "exactly one" check. Local HTTP server only: no Entra ID call.
 */
class AzureIdentityHttpStackTest {

    @Test
    void the_jdk_http_client_is_the_only_azure_http_client_provider() {
        assertThat(ServiceLoader.load(HttpClientProvider.class).stream().map(p -> p.type().getName()))
                .containsExactly("com.azure.core.http.jdk.httpclient.JdkHttpClientProvider");
    }

    @Test
    void default_azure_http_client_is_the_jdk_one_and_sends_a_request() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/token", exchange -> {
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            HttpClient client = HttpClient.createDefault(); // ServiceLoader: azure-core-http-jdk-httpclient
            assertThat(client.getClass().getName()).isEqualTo("com.azure.core.http.jdk.httpclient.JdkHttpClient");
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
            try (var response = client.sendSync(new HttpRequest(HttpMethod.GET, url), Context.NONE)) {
                assertThat(response.getStatusCode()).isEqualTo(200);
                assertThat(response.getBodyAsBinaryData().toString()).isEqualTo("{\"ok\":true}");
            }
        } finally {
            server.stop(0);
        }
    }
}

package com.alexis.payment;

import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.HttpRequest;
import com.azure.core.util.Context;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The HTTP stack azure-identity uses to call Entra ID (azure-core-http-netty, Reactor Netty) works with the versions
 * actually resolved: Netty and Reactor Netty are managed by the Spring Boot BOM, not by the Azure SDK, so the
 * classpath mixes versions the SDK was not released with. Local HTTP server only: no Entra ID call.
 */
class AzureIdentityHttpStackTest {

    @Test
    void default_azure_http_client_sends_a_request_with_the_resolved_netty_versions() throws IOException {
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
            HttpClient client = HttpClient.createDefault(); // ServiceLoader: azure-core-http-netty
            assertThat(client.getClass().getName()).contains("Netty");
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

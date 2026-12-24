package com.finalexec.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A location pin reaches the assistant as a sentence; a voice note gets a polite answer. Fake Bot API. */
class TelegramChannelLocationTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<JsonNode> sent = new CopyOnWriteArrayList<>();
    private final AtomicBoolean delivered = new AtomicBoolean();
    private HttpServer bot;
    private TelegramChannel channel;

    @AfterEach
    void tearDown() {
        channel.stop();
        bot.stop(0);
    }

    @Test
    void locationIsUsedAndVoiceIsAnsweredPolitely() throws Exception {
        bot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bot.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] request = exchange.getRequestBody().readAllBytes();
            String answer = "{\"ok\":true,\"result\":{}}";
            if (path.endsWith("/getMe")) {
                answer = "{\"ok\":true,\"result\":{\"username\":\"bot\"}}";
            } else if (path.endsWith("/getUpdates")) {
                answer = delivered.getAndSet(true) ? "{\"ok\":true,\"result\":[]}" : """
                        {"ok":true,"result":[
                          {"update_id":1,"message":{"message_id":1,"chat":{"id":77,"type":"private"},"from":{"id":42},
                            "location":{"latitude":-23.55,"longitude":-46.63}}},
                          {"update_id":2,"message":{"message_id":2,"chat":{"id":77,"type":"private"},"from":{"id":42},
                            "voice":{"file_id":"v"}}}]}""";
                if (delivered.get()) {
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            } else if (path.endsWith("/sendMessage")) {
                sent.add(mapper.readTree(request));
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        bot.start();
        AgentLinkService links = mock(AgentLinkService.class);
        when(links.speakerFor("telegram", "42"))
                .thenReturn(Optional.of(new AgentLinkService.Speaker("dev", "tavo", Set.of("MEMBER"))));
        AgentConversationService conversations = mock(AgentConversationService.class);
        when(conversations.handleText(any(), any())).thenReturn(new AgentConversationService.Reply("Noted.", null));
        channel = new TelegramChannel("123:abc", mapper, links, conversations, "",
                "http://127.0.0.1:" + bot.getAddress().getPort() + "/bot");
        channel.start();

        AgentConversationService.Speaker tavo =
                new AgentConversationService.Speaker("telegram", "42", "dev", "tavo", Set.of("MEMBER"));
        verify(conversations, timeout(5000)).handleText(eq(tavo),
                eq("I am sharing my location: latitude -23.55, longitude -46.63."));
        long deadline = System.currentTimeMillis() + 5000;
        while (sent.size() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(sent.stream().anyMatch(m -> m.path("text").asText()
                .equals("I can only read text messages, photos and locations.")), sent.toString());
    }
}

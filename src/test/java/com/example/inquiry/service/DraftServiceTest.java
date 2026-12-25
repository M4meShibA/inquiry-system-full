package com.example.inquiry.service;

import com.example.inquiry.model.Inquiry;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AI下書きのテスト。本物のGemini APIは呼ばず、手元に立てた偽のサーバーに答えさせる。 */
class DraftServiceTest {

    private record Answer(int status, String body) {
    }

    private static final String OK = """
            {"candidates":[{"content":{"parts":[
              {"text":"考え中のメモ","thought":true},
              {"text":"お問い合わせ"},{"text":"ありがとうございます。\\n"}]}}]}""";
    private static final String BUSY = "{\"error\":{\"message\":\"overloaded\"}}";

    private final Deque<Answer> answers = new ArrayDeque<>();
    private final List<String> requests = new ArrayList<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI() + "\n"
                    + exchange.getRequestHeaders().getFirst("x-goog-api-key") + "\n"
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            Answer answer = answers.remove();
            byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(answer.status(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private String createDraft(String apiKey) throws Exception {
        Inquiry inquiry = new Inquiry();
        inquiry.setCustomerName("テスト太郎");
        inquiry.setSubject("納期について");
        inquiry.setBody("いつ届きますか?");
        String url = "http://" + server.getAddress().getAddress().getHostAddress() + ":" + server.getAddress().getPort();
        return new DraftService(apiKey, "test-model", url).createDraft(inquiry);
    }

    @Test
    void 問い合わせの内容を送り_返信文だけを受け取る() throws Exception {
        answers.add(new Answer(200, OK));

        // 「考え中」の部分は下書きに含めない
        assertThat(createDraft("test-key")).isEqualTo("お問い合わせありがとうございます。");

        assertThat(requests).hasSize(1);
        assertThat(requests.get(0))
                .startsWith("/v1beta/models/test-model:generateContent\ntest-key\n")
                .contains("テスト太郎", "納期について", "いつ届きますか?");
    }

    @Test
    void 混雑しているときは_自動でやり直す() throws Exception {
        answers.add(new Answer(503, BUSY));
        answers.add(new Answer(200, OK));

        assertThat(createDraft("test-key")).isEqualTo("お問い合わせありがとうございます。");
        assertThat(requests).hasSize(2);
    }

    @Test
    void 混雑が続いたら_3回であきらめる() {
        for (int i = 0; i < 4; i++) {
            answers.add(new Answer(429, BUSY));
        }

        assertThatThrownBy(() -> createDraft("test-key"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("HTTP 429").hasMessageContaining("overloaded").hasMessageContaining("3回");
        assertThat(requests).hasSize(3);
    }

    @Test
    void キーの間違いなどは_やり直さない() {
        answers.add(new Answer(400, "{\"error\":{\"message\":\"API key not valid\"}}"));

        assertThatThrownBy(() -> createDraft("bad-key"))
                .hasMessageContaining("HTTP 400").hasMessageContaining("API key not valid");
        assertThat(requests).hasSize(1);
    }

    @Test
    void JSONでない返答や_空の返答でも_理由の分かるエラーになる() {
        answers.add(new Answer(404, "<html>Not Found</html>"));
        assertThatThrownBy(() -> createDraft("test-key"))
                .isInstanceOf(IOException.class).hasMessageContaining("HTTP 404");

        answers.add(new Answer(200, "{\"candidates\":[{\"finishReason\":\"SAFETY\"}]}"));
        assertThatThrownBy(() -> createDraft("test-key"))
                .isInstanceOf(IOException.class).hasMessageContaining("SAFETY");
    }

    @Test
    void サーバーにつながらないときも_理由の分かるエラーになる() {
        server.stop(0);

        assertThatThrownBy(() -> createDraft("test-key"))
                .isInstanceOf(IOException.class).hasMessageContaining("通信できませんでした");
    }

    @Test
    void キーが未設定なら_通信しない() {
        assertThatThrownBy(() -> createDraft(" ")).hasMessageContaining("GEMINI_API_KEY");
        assertThat(requests).isEmpty();
    }
}

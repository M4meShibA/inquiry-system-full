package com.example.inquiry;

import com.example.inquiry.config.SecurityConfig;
import com.example.inquiry.model.Inquiry;
import com.example.inquiry.model.InquiryStatus;
import com.example.inquiry.repository.InquiryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 画面からDBまでを通したテスト。
 * DBはメモリ上に作り、メールは送らずに記録し、AIのキーは空にする。
 * 手元の data/ や、環境変数に入れた本物のキーは使わない。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:inquiry-test",
        "app.admin.username=test-admin",
        "app.admin.password=test-password",
        "spring.mail.username=shop@example.com",
        "spring.mail.password=dummy",
        "GEMINI_API_KEY="
})
@AutoConfigureMockMvc
class InquiryWebTest {

    /** 送る代わりに記録する、偽のメール送信 */
    static class FakeMailSender extends JavaMailSenderImpl {
        final List<SimpleMailMessage> sent = new ArrayList<>();
        boolean broken = false;

        @Override
        public void send(SimpleMailMessage... messages) {
            if (broken) {
                throw new MailSendException("接続できません");
            }
            sent.addAll(List.of(messages));
        }
    }

    @TestConfiguration
    static class Config {
        @Bean
        FakeMailSender fakeMailSender() {
            return new FakeMailSender();
        }
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private InquiryRepository repository;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private FakeMailSender mail;

    @BeforeEach
    void clear() {
        repository.deleteAll();
        mail.sent.clear();
        mail.broken = false;
    }

    private Inquiry save(String subject, String body) {
        Inquiry inquiry = new Inquiry();
        inquiry.setCustomerName("テスト太郎");
        inquiry.setCustomerEmail("taro@example.com");
        inquiry.setSubject(subject);
        inquiry.setBody(body);
        return repository.save(inquiry);
    }

    private static MockHttpServletRequestBuilder asAdmin(MockHttpServletRequestBuilder request) {
        return request.with(user("test-admin").roles("ADMIN")).with(csrf());
    }

    private static MockHttpServletRequestBuilder contact(String name, String email, String subject, String body) {
        return post("/contact").param("customerName", name).param("customerEmail", email)
                .param("subject", subject).param("body", body);
    }

    private static String url(Inquiry inquiry) {
        return "/admin/inquiries/" + inquiry.getId();
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    // ---------- ログインと安全対策 ----------

    @Test
    void ログインしていない人は_担当者の画面も操作も使えない() throws Exception {
        Inquiry inquiry = save("件名", "本文");

        for (String path : List.of("/admin", "/admin/inquiries", url(inquiry))) {
            mvc.perform(get(path)).andExpect(redirectedUrlPattern("**/login"));
        }
        for (String action : List.of("/delete", "/status", "/replies", "/draft")) {
            mvc.perform(post(url(inquiry) + action).with(csrf()).param("status", "DONE").param("body", "返信"))
                    .andExpect(redirectedUrlPattern("**/login"));
        }

        assertThat(repository.findById(inquiry.getId())).get()
                .extracting(Inquiry::getStatus).isEqualTo(InquiryStatus.NEW);
        assertThat(count("replies")).isZero();
    }

    @Test
    void 正しいパスワードのときだけ_ログインできる() throws Exception {
        mvc.perform(formLogin().user("test-admin").password("test-password"))
                .andExpect(redirectedUrl("/admin/inquiries"));
        mvc.perform(formLogin().user("test-admin").password("wrong"))
                .andExpect(redirectedUrl("/login?error"));
    }

    @Test
    void 管理者のパスワードが未設定なら_起動しない() {
        assertThatThrownBy(() -> new SecurityConfig()
                .userDetailsService("admin", "", new BCryptPasswordEncoder()))
                .hasMessageContaining("ADMIN_PASSWORD");
    }

    @Test
    void CSRFトークンのない送信は_拒否する() throws Exception {
        Inquiry inquiry = save("件名", "本文");

        mvc.perform(contact("太郎", "taro@example.com", "件名", "本文")).andExpect(status().isForbidden());
        mvc.perform(post(url(inquiry) + "/delete").with(user("test-admin").roles("ADMIN")))
                .andExpect(status().isForbidden());

        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    void 問い合わせに書かれたHTMLは_文字として表示する() throws Exception {
        Inquiry inquiry = save("<script>alert(1)</script>", "<img src=x onerror=alert(2)>");

        mvc.perform(asAdmin(get(url(inquiry)))).andExpect(status().isOk())
                .andExpect(content().string(containsString("&lt;script&gt;alert(1)")))
                .andExpect(content().string(not(containsString("<script>alert(1)"))))
                .andExpect(content().string(not(containsString("<img src=x"))));
    }

    // ---------- お客様のフォーム ----------

    @Test
    void お客様は_ログインなしで問い合わせできる() throws Exception {
        mvc.perform(get("/")).andExpect(status().isOk());
        mvc.perform(get("/contact")).andExpect(status().isOk());
        mvc.perform(contact(" 花子 ", "hanako@example.com", "納期について", "いつ届きますか?").with(csrf()))
                .andExpect(redirectedUrl("/contact/thanks"));
        mvc.perform(get("/contact/thanks")).andExpect(status().isOk());

        assertThat(repository.findAll()).singleElement().satisfies(saved -> {
            assertThat(saved.getCustomerName()).isEqualTo("花子");
            assertThat(saved.getStatus()).isEqualTo(InquiryStatus.NEW);
        });
        mvc.perform(asAdmin(get("/admin/inquiries")))
                .andExpect(content().string(containsString("納期について")))
                .andExpect(content().string(containsString("未対応")));
    }

    @Test
    void 入力に不備があれば_保存せずに理由を表示する() throws Exception {
        mvc.perform(contact("", "メールではない", " ", "あ".repeat(4001)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("お名前を入力してください")))
                .andExpect(content().string(containsString("メールアドレスの形式が正しくありません")))
                .andExpect(content().string(containsString("件名を入力してください")))
                .andExpect(content().string(containsString("本文は4000文字以内で入力してください")));

        assertThat(repository.count()).isZero();
    }

    // ---------- 返信 ----------

    @Test
    void 送信しない返信は_履歴だけに残る() throws Exception {
        Inquiry inquiry = save("件名", "本文");

        mvc.perform(asAdmin(post(url(inquiry) + "/replies")).param("body", "社内メモ"))
                .andExpect(redirectedUrl(url(inquiry)));

        assertThat(mail.sent).isEmpty();
        mvc.perform(asAdmin(get(url(inquiry))))
                .andExpect(content().string(containsString("社内メモ")))
                .andExpect(content().string(containsString("(メール未送信)")));
    }

    @Test
    void メール送信すると_お客様に届き_送信済みと記録する() throws Exception {
        // 件名の改行は、メールヘッダーの書き換えに使われるので、取り除く
        Inquiry inquiry = save("納期\r\nBcc: evil@example.com", "本文");

        mvc.perform(asAdmin(post(url(inquiry) + "/replies"))
                .param("body", "明日お届けします").param("aiDraft", "true").param("send", "true"));

        assertThat(mail.sent).singleElement().satisfies(message -> {
            assertThat(message.getTo()).containsExactly("taro@example.com");
            assertThat(message.getFrom()).isEqualTo("shop@example.com");
            assertThat(message.getSubject()).isEqualTo("Re: 納期 Bcc: evil@example.com");
            assertThat(message.getText()).isEqualTo("明日お届けします");
        });
        mvc.perform(asAdmin(get(url(inquiry))))
                .andExpect(content().string(containsString("メール送信済み")))
                .andExpect(content().string(containsString("(AI下書きをもとに作成)")));
    }

    @Test
    void メール送信に失敗したら_保存せずに_書いた文章を画面に戻す() throws Exception {
        Inquiry inquiry = save("件名", "本文");
        mail.broken = true;

        mvc.perform(asAdmin(post(url(inquiry) + "/replies")).param("body", "長い返信").param("send", "true"))
                .andExpect(flash().attribute("error", containsString("接続できません")))
                .andExpect(flash().attribute("draft", "長い返信"));

        assertThat(count("replies")).isZero();
    }

    @Test
    void 空の返信と_長すぎる返信は_保存しない() throws Exception {
        Inquiry inquiry = save("件名", "本文");
        String tooLong = "あ".repeat(4001);

        mvc.perform(asAdmin(post(url(inquiry) + "/replies")).param("body", " ").param("send", "true"))
                .andExpect(flash().attributeExists("error"));
        mvc.perform(asAdmin(post(url(inquiry) + "/replies")).param("body", tooLong).param("send", "true"))
                .andExpect(flash().attributeExists("error"))
                .andExpect(flash().attribute("draft", tooLong));

        assertThat(count("replies")).isZero();
        assertThat(mail.sent).isEmpty();
    }

    @Test
    void AIのキーがなくても_落ちずに理由を表示する() throws Exception {
        Inquiry inquiry = save("件名", "本文");

        mvc.perform(asAdmin(post(url(inquiry) + "/draft")))
                .andExpect(redirectedUrl(url(inquiry)))
                .andExpect(flash().attribute("error", containsString("GEMINI_API_KEY")));
    }

    @Test
    void AIの下書きに失敗しても_書きかけの文章を画面に戻す() throws Exception {
        Inquiry inquiry = save("件名", "本文");

        // 下書きボタンが、返信欄と同じフォームの中にある(= 書きかけの文章も一緒に送られる)
        String html = mvc.perform(asAdmin(get(url(inquiry)))).andReturn().getResponse().getContentAsString();
        int button = html.indexOf("formaction=\"" + url(inquiry) + "/draft\"");
        int reply = html.indexOf("<textarea id=\"reply\"");
        assertThat(button).isPositive().isLessThan(reply);
        assertThat(html.substring(button, reply)).doesNotContain("</form>");

        mvc.perform(asAdmin(post(url(inquiry) + "/draft")).param("body", "書きかけの返信").param("aiDraft", "true"))
                .andExpect(flash().attributeExists("error"))
                .andExpect(flash().attribute("draft", "書きかけの返信"))
                .andExpect(flash().attribute("draftFromAi", true));
    }

    // ---------- 状態と削除 ----------

    @Test
    void 状態を変えられる() throws Exception {
        Inquiry inquiry = save("件名", "本文");

        mvc.perform(asAdmin(post(url(inquiry) + "/status")).param("status", "DONE"));

        assertThat(repository.findById(inquiry.getId())).get()
                .extracting(Inquiry::getStatus).isEqualTo(InquiryStatus.DONE);
    }

    @Test
    void 削除すると_対応履歴も消え_ほかの問い合わせは残る() throws Exception {
        Inquiry target = save("消す", "本文");
        Inquiry other = save("残す", "本文");
        for (Inquiry inquiry : List.of(target, other)) {
            mvc.perform(asAdmin(post(url(inquiry) + "/replies")).param("body", "返信"));
        }

        mvc.perform(asAdmin(post(url(target) + "/delete"))).andExpect(redirectedUrl("/admin/inquiries"));

        assertThat(repository.findAll()).extracting(Inquiry::getSubject).containsExactly("残す");
        assertThat(count("replies")).isEqualTo(1);
        mvc.perform(asAdmin(get(url(target)))).andExpect(status().isNotFound());
    }
}

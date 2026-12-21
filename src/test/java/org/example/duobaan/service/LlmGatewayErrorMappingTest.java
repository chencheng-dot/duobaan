package org.example.duobaan.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;

import org.example.duobaan.config.DuobaanProperties;
import org.example.duobaan.model.ApiProfile;
import org.example.duobaan.model.ApiProfileType;
import org.example.duobaan.model.ChatMode;
import org.example.duobaan.model.dto.ChatResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.ObjectMapper;

/**
 * 非流式对话 HTTP 错误映射单元测试：锁定上游 403/429 等状态码不再被误报成「连接中断」。
 */
@DisplayName("LlmGatewayService 非流式 HTTP 错误文案")
class LlmGatewayErrorMappingTest {

    @Test
    @DisplayName("上游 403（额度耗尽）返回可读 403 文案而非连接中断")
    @SuppressWarnings("unchecked")
    void nonStream403MapsToFriendlyQuotaMessage() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(403);
        when(response.body()).thenReturn(
                "{\"error\":{\"message\":\"Free quota exhausted\",\"code\":\"insufficient_quota\"}}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response);

        ApiProfile profile = new ApiProfile();
        profile.setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        profile.setApiKey("sk-test-never-sent");
        profile.setModel("qwen-test");
        profile.setTimeoutSeconds(30);
        ApiProfileService apiProfileService = mock(ApiProfileService.class);
        when(apiProfileService.getActivePlain(ApiProfileType.LLM)).thenReturn(Optional.of(profile));

        LlmGatewayService service = new LlmGatewayService(
                mock(RestClient.class), httpClient, new ObjectMapper(), new DuobaanProperties(),
                mock(ConfigService.class), apiProfileService);

        ChatResponse resp = service.chat("你好", ChatMode.WORK, null);

        assertTrue(resp.degraded());
        assertTrue(resp.reply().contains("HTTP 403"));
        assertTrue(resp.reply().contains("额度"));
        assertFalse(resp.reply().contains("连接中断"));
    }
}

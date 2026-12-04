package com.jk.amazon2.config;

import com.jk.amazon2.testsupport.IntegrationTestSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class ActuatorHealthIntegrationTest extends IntegrationTestSupport {

    @Autowired
    private MockMvc mockMvc;

    @DisplayName("[성공 케이스] - Redis 서버가 없어도 헬스 체크는 UP이다")
    @Test
    void healthIsUpWithoutRedis() throws Exception {
        // given & when
        MvcResult result = mockMvc.perform(get("/actuator/health")).andReturn();

        // then
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString()).contains("\"status\":\"UP\"");
    }
}

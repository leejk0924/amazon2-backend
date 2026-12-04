package com.jk.amazon2.posting.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class BatchPropertiesTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(BatchConfiguration.class);

    @Test
    @DisplayName("batch.max-duration을 지정하지 않으면 2시간으로 시작한다")
    void maxDuration_defaultsToTwoHours() {
        // given
        ApplicationContextRunner runner = contextRunner;

        // when & then
        runner.run(context -> assertThat(context.getBean(BatchProperties.class).maxDuration())
                .isEqualTo(Duration.ofHours(2)));
    }

    @Test
    @DisplayName("batch.max-duration이 1밀리초면 그 값으로 시작한다")
    void maxDuration_acceptsOneMilli() {
        // given
        ApplicationContextRunner runner = contextRunner.withPropertyValues("batch.max-duration=PT0.001S");

        // when & then
        runner.run(context -> assertThat(context.getBean(BatchProperties.class).maxDuration())
                .isEqualTo(Duration.ofMillis(1)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "-PT1S", "PT0.0005S", "PT10000000000000000S"})
    @DisplayName("batch.max-duration이 1밀리초보다 작거나 밀리초로 표현할 수 없으면 애플리케이션 시작에 실패한다")
    void maxDuration_failsStartupWhenBelowOneMilliOrNotRepresentableInMillis(String maxDuration) {
        // given
        ApplicationContextRunner runner = contextRunner.withPropertyValues("batch.max-duration=" + maxDuration);

        // when & then
        runner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class);
        });
    }
}

package io.github.notificationengine.domain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PlanStepTest {

    @Test
    void computesExponentialBackoffPerAttemptNumber() {
        PlanStep step = new PlanStep(Channel.SMS, 3, 5, 2.0, 30);

        assertThat(step.retryDelaySecondsAfter(0)).isEqualTo(5);
        assertThat(step.retryDelaySecondsAfter(1)).isEqualTo(5);
        assertThat(step.retryDelaySecondsAfter(2)).isEqualTo(10);
        assertThat(step.retryDelaySecondsAfter(3)).isEqualTo(20);
        assertThat(step.retryDelaySecondsAfter(4)).isEqualTo(40);
    }

    @Test
    void capsBackoffAtOneHour() {
        PlanStep step = new PlanStep(Channel.EMAIL, 10, 600, 10.0, 60);

        assertThat(step.retryDelaySecondsAfter(1)).isEqualTo(600);
        assertThat(step.retryDelaySecondsAfter(2)).isEqualTo(3600);
        assertThat(step.retryDelaySecondsAfter(8)).isEqualTo(3600);
    }

    @Test
    void validatesConfiguration() {
        assertThatThrownBy(() -> new PlanStep(null, 1, 5, 2.0, 15))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanStep(Channel.SMS, 0, 5, 2.0, 15))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanStep(Channel.SMS, 1, -1, 2.0, 15))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanStep(Channel.SMS, 1, 5, 0.5, 15))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanStep(Channel.SMS, 1, 5, 2.0, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

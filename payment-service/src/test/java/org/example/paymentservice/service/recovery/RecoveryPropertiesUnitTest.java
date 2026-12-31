package org.example.paymentservice.service.recovery;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class RecoveryPropertiesUnitTest {

    @Test
    void delayDoublesUpToTheMaximum() {
        RecoveryProperties properties = new RecoveryProperties(Duration.ofMinutes(5), Duration.ofHours(4),
                Duration.ofHours(24), 8, Duration.ofHours(1), 20);

        assertThat(IntStream.rangeClosed(1, 8).mapToObj(properties::delayAfter).map(Duration::toMinutes))
                .containsExactly(5L, 10L, 20L, 40L, 80L, 160L, 240L, 240L);
        assertThat(properties.delayAfter(1_000)).isEqualTo(Duration.ofHours(4));
    }
}

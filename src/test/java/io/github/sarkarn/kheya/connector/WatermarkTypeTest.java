package io.github.sarkarn.kheya.connector;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WatermarkTypeTest {

    @Test
    void timestamps_areComparedAsInstants_whateverTheirOffset() {
        WatermarkType type = WatermarkType.TIMESTAMP;
        assertThat(type.compare("2026-01-02T00:00:00Z", "2026-01-02T01:00:00+01:00")).isZero();
        assertThat(type.max("2026-01-02T09:00:00+10:00", "2026-01-01T23:30:00Z")).isEqualTo("2026-01-01T23:30:00Z");
        assertThat(type.compare("2026-01-02", "2026-01-01T23:59:59")).isPositive(); // no offset means UTC
        assertThat(type.max(null, "2026-01-01")).isEqualTo("2026-01-01");
    }

    @Test
    void recordValues_becomeText_andUnusableValuesAreLeftOut() {
        WatermarkType type = WatermarkType.TIMESTAMP;
        assertThat(type.text(Instant.parse("2026-01-02T03:04:05Z"))).isEqualTo("2026-01-02T03:04:05Z");
        assertThat(type.text(OffsetDateTime.of(2026, 1, 2, 5, 4, 5, 0, ZoneOffset.ofHours(2)))).isEqualTo("2026-01-02T03:04:05Z");
        assertThat(type.text(LocalDateTime.of(2026, 1, 2, 3, 4, 5))).isEqualTo("2026-01-02T03:04:05Z");
        assertThat(type.text("not a date")).isNull();
        assertThat(type.text("")).isNull();
        assertThat(type.text(null)).isNull();
        assertThat(WatermarkType.STRING.text("x".repeat(101))).isNull();
    }

    @Test
    void numbers_areComparedNumerically_andStringsAsText() {
        assertThat(WatermarkType.NUMBER.max("9", "10")).isEqualTo("10");
        assertThat(WatermarkType.NUMBER.text(new BigDecimal("1E+3"))).isEqualTo("1000");
        assertThat(WatermarkType.NUMBER.text(42L)).isEqualTo("42");
        assertThat(WatermarkType.STRING.max("9", "10")).isEqualTo("9");
    }

    @Test
    void configValues_areChecked() {
        assertThat(WatermarkType.of("Timestamp")).isEqualTo(WatermarkType.TIMESTAMP);
        assertThatThrownBy(() -> WatermarkType.of("date")).hasMessageContaining("timestamp, number or string");
        assertThatThrownBy(() -> WatermarkType.NUMBER.parse("ten", "watermark"))
                .hasMessage("watermark 'ten' is not a valid number");
    }
}

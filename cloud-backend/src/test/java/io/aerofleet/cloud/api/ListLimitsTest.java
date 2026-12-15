package io.aerofleet.cloud.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ListLimits#clamp(Integer)} 单测：列表端点统一上限的边界语义。
 */
@DisplayName("ListLimits 列表上限")
class ListLimitsTest {

    @Test
    @DisplayName("未传 limit 用默认值")
    void nullUsesDefault() {
        assertThat(ListLimits.clamp(null)).isEqualTo(ListLimits.DEFAULT);
    }

    @Test
    @DisplayName("0 与负数用默认值")
    void nonPositiveUsesDefault() {
        assertThat(ListLimits.clamp(0)).isEqualTo(ListLimits.DEFAULT);
        assertThat(ListLimits.clamp(-1)).isEqualTo(ListLimits.DEFAULT);
    }

    @Test
    @DisplayName("正常值原样返回")
    void positiveValuePassesThrough() {
        assertThat(ListLimits.clamp(1)).isEqualTo(1);
        assertThat(ListLimits.clamp(500)).isEqualTo(500);
    }

    @Test
    @DisplayName("超过上限截到上限（边界值本身不截）")
    void overMaxIsCapped() {
        assertThat(ListLimits.clamp(ListLimits.MAX)).isEqualTo(ListLimits.MAX);
        assertThat(ListLimits.clamp(ListLimits.MAX + 1)).isEqualTo(ListLimits.MAX);
        assertThat(ListLimits.clamp(Integer.MAX_VALUE)).isEqualTo(ListLimits.MAX);
    }
}

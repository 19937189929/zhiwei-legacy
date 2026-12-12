package com.zhiwei.agent.common.util;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TextsTest {

    @Test
    void keepsShortTextAndStripsWhitespace() {
        assertThat(Texts.truncate("  知微  ", 10)).isEqualTo("知微");
        assertThat(Texts.truncate(null, 10)).isEmpty();
    }

    @Test
    void resultNeverExceedsMaxLength() {
        String truncated = Texts.truncate("a".repeat(600), 500);
        assertThat(truncated).hasSize(500).endsWith("…");
    }

    @Test
    void countsCodePointsAndDoesNotSplitSurrogatePairs() {
        // 每个 emoji 是 1 个码点、2 个 char；截到 3 个码点应保留 2 个 emoji 加省略号
        String truncated = Texts.truncate("😀😀😀😀", 3);
        assertThat(truncated).isEqualTo("😀😀…");
        assertThat(truncated.codePointCount(0, truncated.length())).isEqualTo(3);
    }
}

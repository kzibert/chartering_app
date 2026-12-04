package com.chartering.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TextTest {

    @Test
    void blankMeansNullEmptyOrWhitespace() {
        assertThat(Text.isBlank(null)).isTrue();
        assertThat(Text.isBlank("")).isTrue();
        assertThat(Text.isBlank(" \t\n")).isTrue();
        assertThat(Text.isBlank(" x ")).isFalse();
        assertThat(Text.hasText(" x ")).isTrue();
        assertThat(Text.hasText(" ")).isFalse();
    }

    @Test
    void theThreeToNullVariantsDifferOnlyInWhatTheyRemove() {
        String padded = "  desk  "; // em spaces: strip removes them, trim does not
        assertThat(Text.trimToNull(padded)).isEqualTo(padded);
        assertThat(Text.stripToNull(padded)).isEqualTo("desk");
        assertThat(Text.blankToNull(" desk ")).isEqualTo(" desk ");

        assertThat(Text.trimToNull(" desk ")).isEqualTo("desk");
        assertThat(Text.trimToNull("  ")).isNull();
        assertThat(Text.stripToNull(null)).isNull();
        assertThat(Text.blankToNull("")).isNull();
    }

    @Test
    void truncateCutsWithoutAMarkerAndKeepsNull() {
        assertThat(Text.truncate(null, 3)).isNull();
        assertThat(Text.truncate("abc", 3)).isEqualTo("abc");
        assertThat(Text.truncate("abcd", 3)).isEqualTo("abc");
    }

    @Test
    void abbreviateFlattensAndMarksTheCut() {
        assertThat(Text.abbreviate(null)).isEmpty();
        assertThat(Text.abbreviate("  a \n\n b ")).isEqualTo("a b");
        String cut = Text.abbreviate("x".repeat(301));
        assertThat(cut).hasSize(301).endsWith("…");
    }
}

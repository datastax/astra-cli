package com.dtsx.astra.cli.unit.utils;

import com.dtsx.astra.cli.utils.HttpUtils;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class HttpUtilsFormTest {
    @Test
    void formEncode_percent_encodes_keys_and_values() {
        var encoded = HttpUtils.formEncode(List.of(Map.entry("a b", "c&d=e"), Map.entry("k", "ü")));

        assertThat(encoded).isEqualTo("a+b=c%26d%3De&k=%C3%BC");
    }

    @Test
    void formDecode_is_the_inverse_of_formEncode() {
        var decoded = HttpUtils.formDecode(HttpUtils.formEncode(List.of(Map.entry("a b", "c&d=e"), Map.entry("k", "ü"))));

        assertThat(decoded).isEqualTo(Map.of("a b", "c&d=e", "k", "ü"));
    }

    @Test
    void formDecode_keeps_the_first_value_and_ignores_empty_input_and_pairs_without_a_value() {
        assertThat(HttpUtils.formDecode("")).isEmpty();
        assertThat(HttpUtils.formDecode("a=1&a=2&b")).isEqualTo(Map.of("a", "1"));
    }
}

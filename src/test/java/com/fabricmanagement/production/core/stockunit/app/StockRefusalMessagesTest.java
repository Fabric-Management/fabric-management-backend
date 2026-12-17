package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Every stock refusal has a British English and a Turkish sentence with the same arguments, and no
 * sentence shows its code to the reader (QC-STOP-1 B1, B7).
 */
class StockRefusalMessagesTest {

  private static final String PREFIX = "stock.refusal.";
  private static final Pattern ARGUMENT = Pattern.compile("\\{(\\d+)}");

  @Test
  void everyRefusalCodeIsWrittenInBothLanguagesWithTheSameArguments() throws Exception {
    Properties english = load("i18n/messages_en.properties");
    Properties turkish = load("i18n/messages_tr.properties");
    Set<String> codes = new TreeSet<>();
    for (Field field : StockRefusals.class.getDeclaredFields()) {
      if (Modifier.isPublic(field.getModifiers())
          && Modifier.isStatic(field.getModifiers())
          && field.getType() == String.class) {
        codes.add((String) field.get(null));
      }
    }
    codes.addAll(
        Set.of(
            "BATCH_TRACKED_BY_UNIT",
            "STOCK_HELD_BY_ANOTHER_OWNER",
            "STOCK_UNIT_NOT_RELEASED",
            "BATCH_NOT_CONSUMABLE"));
    assertThat(codes).hasSizeGreaterThanOrEqualTo(20);

    for (String code : codes) {
      String en = english.getProperty(PREFIX + code);
      String tr = turkish.getProperty(PREFIX + code);
      assertThat(en).as("English sentence for %s", code).isNotBlank();
      assertThat(tr).as("Turkish sentence for %s", code).isNotBlank();
      assertThat(arguments(tr)).as("arguments of %s", code).isEqualTo(arguments(en));
      assertThat(en).as("%s shows no code", code).doesNotContain(code).doesNotContain("!");
      assertThat(tr).as("%s shows no code", code).doesNotContain(code).doesNotContain("!");
      assertThat(tr).as("%s is translated", code).isNotEqualTo(en);
    }
  }

  private static Set<String> arguments(String sentence) {
    return ARGUMENT
        .matcher(sentence)
        .results()
        .map(match -> match.group(1))
        .collect(Collectors.toSet());
  }

  private static Properties load(String resource) throws IOException {
    Properties properties = new Properties();
    try (var stream =
        StockRefusalMessagesTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertThat(stream).as(resource).isNotNull();
      properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
    }
    return properties;
  }
}

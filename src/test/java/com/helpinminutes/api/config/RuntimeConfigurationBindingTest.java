package com.helpinminutes.api.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class RuntimeConfigurationBindingTest {
  @Test
  void bindsPaymentSwitchesIndependentlyInsteadOfSilentlyFallingBack() {
    var binder = new Binder(new MapConfigurationPropertySource(Map.of(
        "app.payments.online-enabled", "true", "app.payments.ledger-enabled", "true",
        "app.payments.payouts-enabled", "false", "app.payments.commission-bps", "1750",
        "app.payments.min-payout-paise", "10000")));
    var settings = binder.bind("app.payments", AppProperties.Payments.class).get();
    assertTrue(settings.onlineEnabled());
    assertTrue(settings.ledgerEnabled());
    assertFalse(settings.payoutsEnabled());
    assertEquals(1750, settings.commissionBps());
  }

  @Test
  void bindsMatchingFreshnessWithLegacyConstructorStillAvailableToTests() {
    var binder = new Binder(new MapConfigurationPropertySource(Map.of(
        "app.matching.h3-resolution", "9", "app.matching.max-k-ring", "6",
        "app.matching.offer-fanout", "8", "app.matching.helper-stale-after-seconds", "30",
        "app.matching.offer-ttl-seconds", "45", "app.matching.pull-feed-radius-meters", "15000",
        "app.matching.max-live-offers-per-helper", "2")));
    var settings = binder.bind("app.matching", AppProperties.Matching.class).get();
    assertEquals(30, settings.helperStaleAfterSeconds());
    assertEquals(15000, settings.pullFeedRadiusMeters());
  }
}

package com.coffiness.calfit.storage.db.core.security;

import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties("app.demo-quota")
public class DemoQuotaProperties implements InitializingBean {
  private Map<String, Integer> maximums = defaults();

  public Map<String, Integer> getMaximums() {
    return Map.copyOf(maximums);
  }

  public void setMaximums(Map<String, Integer> values) {
    maximums = new HashMap<>(values);
  }

  public void setMaximum(String table, int maximum) {
    Map<String, Integer> next = new HashMap<>(maximums);
    next.put(table, maximum);
    maximums = next;
  }

  private static Map<String, Integer> defaults() {
    Map<String, Integer> values = new HashMap<>();
    for (DemoQuotaResource resource : DemoQuotaResource.values())
      values.put(resource.table(), resource.maximum());
    return values;
  }

  @Override
  public void afterPropertiesSet() {
    if (!maximums.keySet().equals(defaults().keySet())
        || maximums.values().stream()
            .anyMatch(value -> value == null || value < 1 || value > 100000))
      throw new IllegalArgumentException("Invalid app.demo-quota.maximums");
  }
}

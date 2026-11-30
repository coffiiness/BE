package com.coffiness.calfit.storage.db.core.security;

import com.coffiness.calfit.storage.db.core.TenantBaseEntity;
import jakarta.persistence.Table;
import java.util.List;
import org.hibernate.boot.Metadata;
import org.hibernate.boot.spi.BootstrapContext;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.spi.EventType;
import org.hibernate.event.spi.PreInsertEventListener;
import org.hibernate.event.spi.PreUpdateEventListener;
import org.hibernate.integrator.spi.Integrator;
import org.hibernate.jpa.boot.spi.IntegratorProvider;
import org.hibernate.service.spi.SessionFactoryServiceRegistry;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DemoQuotaHibernateConfig {
  @Bean
  public HibernatePropertiesCustomizer demoQuotaCustomizer(DemoQuota quota) {
    PreInsertEventListener listener =
        event -> {
          if (event.getEntity() instanceof TenantBaseEntity entity) {
            // Use the Hibernate-assigned tenant from the persistent entity, never an HTTP tenant
            // header.
            String tenantId = entity.getTenantId();
            if (tenantId == null) {
              String[] names = event.getPersister().getPropertyNames();
              for (int index = 0; index < names.length; index++)
                if ("tenantId".equals(names[index])) tenantId = (String) event.getState()[index];
            }
            // Before-execution @TenantId generation may not yet have populated entity state.
            // The persistence session is the authority for the tenant of a new row.
            if (tenantId == null
                && event.getSession().getTenantIdentifierValue() instanceof String sessionTenant)
              tenantId = sessionTenant;
            if (com.coffiness.calfit.support.security.PublicApplicationAccessPolicy
                .DEMO_WORKSPACE_ID
                .toString()
                .equals(tenantId)) {
              DemoQuotaResource resource =
                  DemoQuotaResource.fromTable(entity.getClass().getAnnotation(Table.class).name());
              String resolved = tenantId;
              event
                  .getSession()
                  .doWork(connection -> quota.reserve(connection, resolved, resource, 1));
            }
          }
          return false;
        };
    // Implicit dirty checking must also acquire the workspace before issuing an UPDATE. Explicit
    // locking reads and bulk DML acquire it earlier at their service/repository entry points.
    PreUpdateEventListener updates =
        event -> {
          if (event.getEntity() instanceof TenantBaseEntity entity)
            event
                .getSession()
                .doWork(connection -> quota.lockWorkspace(connection, entity.getTenantId()));
          return false;
        };
    return settings ->
        settings.put(
            "hibernate.integrator_provider",
            (IntegratorProvider) () -> List.of(new QuotaIntegrator(listener, updates)));
  }

  private static final class QuotaIntegrator implements Integrator {
    private final PreInsertEventListener listener;
    private final PreUpdateEventListener updates;

    private QuotaIntegrator(PreInsertEventListener listener, PreUpdateEventListener updates) {
      this.listener = listener;
      this.updates = updates;
    }

    @Override
    public void integrate(
        Metadata metadata, BootstrapContext context, SessionFactoryImplementor factory) {
      java.util.Objects.requireNonNull(
              factory.getServiceRegistry().getService(EventListenerRegistry.class),
              "Expected event listener registry")
          .appendListeners(EventType.PRE_INSERT, listener);
      java.util.Objects.requireNonNull(
              factory.getServiceRegistry().getService(EventListenerRegistry.class),
              "Expected event listener registry")
          .appendListeners(EventType.PRE_UPDATE, updates);
    }

    @Override
    public void disintegrate(
        SessionFactoryImplementor factory, SessionFactoryServiceRegistry registry) {}
  }
}

package com.formbuilder;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;

/**
 * grants-dpp is never auto-altered by the application, so tests create the mapped tables in the
 * in-memory database themselves. Safe to call from any number of test classes sharing the context.
 */
public final class GrantsTestSchema {

    private GrantsTestSchema() {
    }

    public static synchronized void ensure(EntityManagerFactory grantsEmf) {
        EntityManager em = grantsEmf.createEntityManager();
        try {
            em.createQuery("select count(u) from GrantsUser u").getSingleResult();
            return;
        } catch (RuntimeException missingTables) {
            // schema not created yet
        } finally {
            em.close();
        }
        grantsEmf.unwrap(SessionFactory.class).getSchemaManager().exportMappedObjects(true);
    }
}

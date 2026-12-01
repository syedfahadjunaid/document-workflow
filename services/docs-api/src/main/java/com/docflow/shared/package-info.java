/**
 * Building blocks every module may use: errors, the signed-in {@link com.docflow.shared.Actor},
 * security, tenancy ({@link com.docflow.shared.CurrentTenant}) and configuration.
 *
 * <p>Marked as an OPEN application module, so Spring Modulith lets every other module depend
 * on all of it. Nothing in here depends on a business module.
 */
@ApplicationModule(type = ApplicationModule.Type.OPEN)
package com.docflow.shared;

import org.springframework.modulith.ApplicationModule;

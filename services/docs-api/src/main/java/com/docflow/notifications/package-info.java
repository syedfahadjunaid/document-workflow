/**
 * Notifications: emails about review tasks and outcomes, driven by the workflow module's events
 * through the outbox (Spring Modulith's event publication registry), sent at most once per dedup key.
 */
package com.docflow.notifications;

/**
 * Tamper-evident review decisions: every approval and rejection is signed with the server's
 * Ed25519 key ({@link com.docflow.signatures.SigningKeys}, a PKCS#12 keystore on the API's own
 * volume) and appended to the tenant's hash chain ({@link com.docflow.signatures.Signatures}).
 * The chain can be checked at any time; the first changed, removed or inserted entry shows.
 *
 * <p>Used by the workflow module (it signs each decision, and builds approval certificates from the
 * signatures). Depends on nothing but shared.
 */
package com.docflow.signatures;

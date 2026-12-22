/**
 * Patient original documents: upload, metadata, transfer, storage and durable deletion.
 *
 * <p>Owns the document HTTP controller, upload reservation and attempt journal, metadata and byte persistence,
 * storage configuration and filesystem/S3 implementations, transfer gate, writer ownership, recovery worker,
 * accepted deletion operations and private diagnostics projections. Storage-specific implementations live
 * alongside the document application classes because they collaborate on the same attempt and deletion journals.
 *
 * <p>The package refers to the core patient lock, detail lookup, deletion orchestration and patient error
 * handling in {@code com.docukore.cabinet.patient}. It does not own the patient entity or the Flyway functions
 * invoked by the deletion journal.
 */
package com.docukore.cabinet.patient.document;

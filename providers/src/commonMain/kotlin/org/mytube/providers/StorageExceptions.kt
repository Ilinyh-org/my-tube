package org.mytube.providers

/**
 * Errors surfaced by storage providers (spec §5.3: permission failures must be
 * detected and displayed with understandable messages).
 */
sealed class StorageException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Auth/access failure (401/403) — wrong credentials or insufficient permissions. */
class StoragePermissionException(message: String, cause: Throwable? = null) : StorageException(message, cause)

/** Requested object/collection does not exist (404). */
class StorageNotFoundException(message: String, cause: Throwable? = null) : StorageException(message, cause)

/** Backend rejected or failed the operation for another reason. */
class StorageOperationException(message: String, cause: Throwable? = null) : StorageException(message, cause)

package com.docukore.cabinet.patient.document;

/** Journals outbound provider calls; only a normal provider response is marked successful. */
public interface DocumentTransferObserver
{
    /** Compatibility observer for callers without durable transfer journaling. */
    DocumentTransferObserver NONE = new DocumentTransferObserver()
    {
    };

    /** Records an impending call; handle is null until a multipart create returns.
     * @param phase fixed operation phase
     * @param providerHandle provider's multipart identifier when available
     */
    default void before(String phase, String providerHandle)
    {
    }

    /** Cooperative cancellation checkpoint during bounded transfer work. */
    default void checkpoint()
    {
        // No durable journal for standalone storage consumers.
    }

    /** Records the exact multipart part before dispatch.
     * @param uploadId provider's multipart identifier
     * @param number one-based part number
     */
    default void beforePart(String uploadId, int number)
    {
        before("PART", uploadId);
    }

    /** Records positive local evidence that the exact outstanding mutation never reached the transport.
     * @param phase fixed operation phase
     */
    default void notSent(String phase)
    {
    }

    /** Records a normal response; an unknown outcome deliberately has no matching callback.
     * @param phase fixed operation phase
     * @param providerHandle provider's multipart identifier when available
     */
    default void succeeded(String phase, String providerHandle)
    {
    }
}

package com.docukore.cabinet.patient.document;

import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttribute;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;

/** Per-mutation evidence from the synchronous SDK pipeline. An uninstrumented client proves nothing. */
final class S3DispatchWitness
{
    /** SDK attributes are local to the call; this key and the witness do not go on the wire. */
    private static final ExecutionAttribute<S3DispatchWitness> KEY =
        new ExecutionAttribute<>("DocumentDispatchWitness");
    /** Only the installed interceptor can attest that it observed this execution. */
    private boolean observed;
    /** Sticky across the entire call, including any subsequent transport failure. */
    private boolean possiblySent;

    void attach(AwsRequestOverrideConfiguration.Builder request)
    {
        request.putExecutionAttribute(KEY, this);
    }

    boolean knownNotSent()
    {
        return observed && !possiblySent;
    }

    /** Stateless per-client observer; never infer delivery or non-delivery from an exception or its message. */
    static final class Interceptor implements ExecutionInterceptor
    {
        @Override
        public void beforeExecution(Context.BeforeExecution context, ExecutionAttributes attributes)
        {
            var witness = attributes.getAttribute(KEY);
            if (witness != null)
            {
                witness.observed = true;
            }
        }

        @Override
        public void beforeTransmission(Context.BeforeTransmission context, ExecutionAttributes attributes)
        {
            var witness = attributes.getAttribute(KEY);
            if (witness != null)
            {
                witness.possiblySent = true;
            }
        }
    }
}

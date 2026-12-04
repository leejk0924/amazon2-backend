package com.jk.amazon2.posting.exception;

public class BatchAlreadyRunningException extends PostingException {
    public BatchAlreadyRunningException() {
        super(PostingErrorCode.BATCH_ALREADY_RUNNING);
    }
}

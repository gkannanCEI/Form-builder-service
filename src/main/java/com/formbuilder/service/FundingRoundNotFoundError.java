package com.formbuilder.service;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(HttpStatus.NOT_FOUND)
public class FundingRoundNotFoundError extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private final Object programRoundId;

    public FundingRoundNotFoundError(Object programRoundId) {
        super("Funding round " + programRoundId + " does not exist.");
        this.programRoundId = programRoundId;
    }

    public Object getProgramRoundId() {
        return programRoundId;
    }
}

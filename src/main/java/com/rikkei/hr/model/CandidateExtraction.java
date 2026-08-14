package com.rikkei.hr.model;

import java.util.List;

/**
 * Record chứa dữ liệu thô trích xuất từ CV bằng LLM.
 */
public record CandidateExtraction(
    String fullName,
    String phone,
    String email,
    List<String> skills,
    int yearsExperience
) {}

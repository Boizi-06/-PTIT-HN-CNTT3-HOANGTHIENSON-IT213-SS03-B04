package com.rikkei.hr.service;

import com.rikkei.hr.entity.Candidate;
import com.rikkei.hr.model.CandidateExtraction;
import com.rikkei.hr.repository.CandidateRepository;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.regex.Pattern;

/**
 * Service xử lý quy trình ETL Resume:
 * 1. Extract & Transform (LLM Call): Đặt BÊN NGOÀI @Transactional để giải phóng DB Connection Pool.
 * 2. Validate: Kiểm tra tính hợp lệ của dữ liệu.
 * 3. Load: Đóng gói và lưu dữ liệu vào Database có @Transactional.
 */
@Service
public class CandidateETLService {

    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9+_.-]+@(.+)$");

    private final ChatModel chatModel;
    private final CandidateRepository candidateRepository;

    public CandidateETLService(ChatModel chatModel, CandidateRepository candidateRepository) {
        this.chatModel = chatModel;
        this.candidateRepository = candidateRepository;
    }

    /**
     * Phương thức chính thực hiện luồng ETL
     */
    public Candidate processResume(String resumeText) {
        if (resumeText == null || resumeText.trim().isEmpty()) {
            throw new IllegalArgumentException("Văn bản CV không được để trống!");
        }

        // BƯỚC 1: EXTRACT & TRANSFORM (Không nằm trong @Transactional)
        CandidateExtraction extraction = extractDataFromResume(resumeText);

        // BƯỚC 2: VALIDATION (Kiểm tra nghiệp vụ)
        validateCandidateData(extraction);

        // BƯỚC 3: LOAD (Lưu vào Database có @Transactional)
        return saveCandidateToDatabase(extraction);
    }

    /**
     * Extract & Transform dữ liệu bằng LLM
     */
    private CandidateExtraction extractDataFromResume(String resumeText) {
        BeanOutputConverter<CandidateExtraction> converter = new BeanOutputConverter<>(CandidateExtraction.class);

        String promptText = """
                [ROLE] Bạn là hệ thống tự động bóc tách CV cho Rikkei Academy HR.
                Hãy trích xuất dữ liệu ứng viên từ văn bản CV thô dưới đây:
                \"\"\"
                {resumeText}
                \"\"\"
                
                [STRICT RULES]
                1. TUYỆT ĐỐI KHÔNG sử dụng Markdown code block (KHÔNG bọc ```json).
                2. KHÔNG thêm bất kỳ câu mở đầu hay giải thích nào.
                
                {formatInstructions}
                """;

        PromptTemplate template = new PromptTemplate(promptText);
        template.add("resumeText", resumeText);
        template.add("formatInstructions", converter.getFormatInstructions());

        Prompt prompt = template.create();
        String rawResponse = chatModel.call(prompt).getResult().getOutput().getContent();

        return converter.convert(rawResponse);
    }

    /**
     * Validation nghiệp vụ
     */
    private void validateCandidateData(CandidateExtraction extraction) {
        // Validation 1: Họ tên không được rỗng
        if (extraction.fullName() == null || extraction.fullName().trim().isEmpty()) {
            throw new IllegalArgumentException("Lỗi Validation: Họ tên ứng viên không được để trống!");
        }

        // Validation 2: Email đúng định dạng Regex
        if (extraction.email() == null || !EMAIL_PATTERN.matcher(extraction.email()).matches()) {
            throw new IllegalArgumentException("Lỗi Validation: Email ứng viên không hợp lệ: " + extraction.email());
        }

        // Validation 3: Số năm kinh nghiệm phải >= 0
        if (extraction.yearsExperience() < 0) {
            throw new IllegalArgumentException("Lỗi Validation: Số năm kinh nghiệm phải >= 0! Giá trị: " + extraction.yearsExperience());
        }
    }

    /**
     * Load: Lưu dữ liệu xuống DB (Giữ transaction ngắn)
     */
    @Transactional
    protected Candidate saveCandidateToDatabase(CandidateExtraction extraction) {
        String skillsStr = extraction.skills() != null ? String.join(", ", extraction.skills()) : "";

        Candidate candidate = new Candidate(
                extraction.fullName(),
                extraction.phone(),
                extraction.email(),
                skillsStr,
                extraction.yearsExperience()
        );

        return candidateRepository.save(candidate);
    }
}

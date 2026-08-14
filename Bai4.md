# Bài 4: Sáng tạo — Module ETL Resume Parser (Rikkei Academy HR)

## 1. Sơ đồ ASCII mô tả luồng dữ liệu ETL (Data Flow Diagram)

```text
+---------------------------------------------------------------------------------------------------+
|                                      CV RAW TEXT (Văn bản thô)                                    |
+---------------------------------------------------------------------------------------------------+
                                                  |
                                                  v
+---------------------------------------------------------------------------------------------------+
| 1. EXTRACT & TRANSFORM (Không mở @Transactional)                                                  |
|    - Tạo PromptTemplate + BeanOutputConverter                                                     |
|    - Gọi LLM API (Ollama / OpenRouter) ---> Mất 5s-15s (Tốc độ mạng/Inference)                    |
|    - Trích xuất JSON sạch thành Java Record CandidateExtraction                                   |
+---------------------------------------------------------------------------------------------------+
                                                  |
                                                  v
+---------------------------------------------------------------------------------------------------+
| 2. VALIDATION (Kiểm tra dữ liệu nghiệp vụ)                                                       |
|    - Kiểm tra fullName không được rỗng                                                            |
|    - Kiểm tra email hợp lệ (Regex check)                                                          |
|    - Kiểm tra yearsExperience >= 0                                                                |
+---------------------------------------------------------------------------------------------------+
                                    |                           |
                            (Thỏa mãn)                  (Vi phạm validation)
                                    |                           |
                                    v                           v
+-----------------------------------+   +---------------------------------------------------+
| 3. LOAD (Trong @Transactional ngắn)|   | Báo lỗi IllegalArgumentException (HTTP 400)      |
|    - Mở DB Connection từ HikariCP |   | Không mở bất kỳ DB Connection nào                |
|    - Chuyển Record -> Entity      |   +---------------------------------------------------+
|    - Save Database qua Repository |
|    - Commit Transaction & Trả về |
+-----------------------------------+
```

---

## 2. Bài phân tích kiến trúc Trade-Off: Đặt cuộc gọi LLM API trong vs ngoài `@Transactional`

Đứng dưới góc độ Kỹ sư giải pháp (Solution Architect), việc xử lý quản lý Giao dịch (Transaction Management) khi kết hợp với các tác vụ I/O mạng như cuộc gọi API LLM là vô cùng quan trọng.

### 🔴 Trường hợp A: Đặt toàn bộ phương thức (bao gồm gọi LLM API) trong `@Transactional`
```java
@Transactional // ❌ NGUY HIỂM!
public Candidate processResume(String resumeText) {
    CandidateExtraction extraction = extractDataFromResume(resumeText); // Gọi LLM tốn 5s - 15s
    validateCandidateData(extraction);
    return saveCandidateToDatabase(extraction);
}
```

- **Nhược điểm nghiêm trọng (Kiệt quệ Connection Pool - HikariCP Starvation):**
  - Ngay khi bước vào phương thức `@Transactional`, Spring JPA sẽ xin cấp phát 1 **Database Connection** từ HikariCP Pool.
  - Cuộc gọi LLM API thông qua mạng internet/mô hình local tốn trung bình từ **5 đến 15 giây** (thậm chí 30 giây nếu mô hình quá tải).
  - Trong suốt 15 giây này, DB Connection bị khóa chặt và nằm ở trạng thái **chờ rảnh rỗi (Idle)** dù chưa hề thực hiện bất kỳ câu lệnh SQL `INSERT`/`UPDATE` nào.
  - Khi có 10-20 người dùng gửi CV đồng thời, toàn bộ 10 DB Connections mặc định của HikariCP sẽ bị chiếm dụng hết. Các request HTTP khác trong hệ thống (như login, xem danh sách) sẽ bị tắc nghẽn và tung ra lỗi `HikariPool-1 - Connection is not available, request timed out after 30000ms`.

---

### 🟢 Trường hợp B: Tách biệt cuộc gọi LLM API ra BÊN NGOÀI `@Transactional` (Giải pháp tối ưu)
```java
// ✅ NÊN DÙNG: Không đặt @Transactional ở phương thức tổng
public Candidate processResume(String resumeText) {
    // 1. Gọi LLM API (Chạy ngoài Transaction - 0 giây chiếm DB Connection)
    CandidateExtraction extraction = extractDataFromResume(resumeText);
    
    // 2. Validate nghiệp vụ (Chạy ngoài Transaction)
    validateCandidateData(extraction);
    
    // 3. Chỉ mở Transaction khi bắt đầu thao tác ghi vào DB (Thời gian chiếm DB ~ 2ms)
    return saveCandidateToDatabase(extraction);
}

@Transactional
protected Candidate saveCandidateToDatabase(CandidateExtraction extraction) {
    return candidateRepository.save(new Candidate(...));
}
```

- **Ưu điểm lớn:**
  - **Tối ưu hiệu năng Connection Pool:** DB Connection chỉ được cấp phát ở Bước 3 (thời gian ghi SQL chỉ mất khoảng **2 - 5ms**).
  - **Khả năng chịu tải (High Throughput):** Hệ thống có thể xử lý hàng nghìn cuộc gọi LLM song song mà không sợ bị cạn kiệt DB Connection Pool.
  - **Xử lý Rollback an toàn:** Nếu bước Validation hoặc bước trích xuất LLM bị lỗi, hệ thống chưa hề mở Transaction nên không tốn chi phí rollback hay khóa bảng dữ liệu.

---

## 3. Mã nguồn Java hoàn chỉnh cho 4 thành phần

### 3.1. Record: [CandidateExtraction.java](file:///c:/Users/admin/OneDrive/Desktop/IT213/session%203/Bai4/src/main/java/com/rikkei/hr/model/CandidateExtraction.java)
```java
package com.rikkei.hr.model;

import java.util.List;

public record CandidateExtraction(
    String fullName,
    String phone,
    String email,
    List<String> skills,
    int yearsExperience
) {}
```

---

### 3.2. JPA Entity: [Candidate.java](file:///c:/Users/admin/OneDrive/Desktop/IT213/session%203/Bai4/src/main/java/com/rikkei/hr/entity/Candidate.java)
```java
package com.rikkei.hr.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "candidates")
public class Candidate {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "full_name", nullable = false)
    private String fullName;

    @Column(name = "phone")
    private String phone;

    @Column(name = "email", nullable = false, unique = true)
    private String email;

    @Column(name = "skills", columnDefinition = "TEXT")
    private String skills;

    @Column(name = "years_experience")
    private Integer yearsExperience;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();

    public Candidate() {}

    public Candidate(String fullName, String phone, String email, String skills, Integer yearsExperience) {
        this.fullName = fullName;
        this.phone = phone;
        this.email = email;
        this.skills = skills;
        this.yearsExperience = yearsExperience;
    }

    // Getters & Setters ...
}
```

---

### 3.3. Repository: [CandidateRepository.java](file:///c:/Users/admin/OneDrive/Desktop/IT213/session%203/Bai4/src/main/java/com/rikkei/hr/repository/CandidateRepository.java)
```java
package com.rikkei.hr.repository;

import com.rikkei.hr.entity.Candidate;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface CandidateRepository extends JpaRepository<Candidate, Long> {
    Optional<Candidate> findByEmail(String email);
    boolean existsByEmail(String email);
}
```

---

### 3.4. Service: [CandidateETLService.java](file:///c:/Users/admin/OneDrive/Desktop/IT213/session%203/Bai4/src/main/java/com/rikkei/hr/service/CandidateETLService.java)
```java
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

@Service
public class CandidateETLService {

    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9+_.-]+@(.+)$");

    private final ChatModel chatModel;
    private final CandidateRepository candidateRepository;

    public CandidateETLService(ChatModel chatModel, CandidateRepository candidateRepository) {
        this.chatModel = chatModel;
        this.candidateRepository = candidateRepository;
    }

    public Candidate processResume(String resumeText) {
        if (resumeText == null || resumeText.trim().isEmpty()) {
            throw new IllegalArgumentException("Văn bản CV không được để trống!");
        }

        // BƯỚC 1: EXTRACT & TRANSFORM (Không có @Transactional)
        CandidateExtraction extraction = extractDataFromResume(resumeText);

        // BƯỚC 2: VALIDATION (3 bước kiểm tra nghiệp vụ)
        validateCandidateData(extraction);

        // BƯỚC 3: LOAD (Mở @Transactional ngắn để lưu vào DB)
        return saveCandidateToDatabase(extraction);
    }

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
```

---

## 4. Minh chứng chạy thực tế (Real-world Text Log)

### 📥 **Văn bản CV thô đầu vào (Input Raw Resume):**
```text
ỨNG VIÊN: HOÀNG THIỆN SƠN
Email liên hệ: thien son.ptit@gmail.com
SĐT: 0988123456
Tóm tắt kinh nghiệm: Đã làm lập trình viên Java Spring Boot và ReactJS hơn 3 năm tại các dự án Logistics và E-commerce. Có kỹ năng mạnh về Microservices, Docker, Kubernetes, MySQL, và Spring AI.
```

### 📤 **Kết quả JSON sạch trả về từ LLM:**
```json
{
  "fullName": "Hoàng Thiện Sơn",
  "phone": "0988123456",
  "email": "thienson.ptit@gmail.com",
  "skills": ["Java", "Spring Boot", "ReactJS", "Microservices", "Docker", "Kubernetes", "MySQL", "Spring AI"],
  "yearsExperience": 3
}
```

### 💾 **Kết quả lưu vào Database (Bảng `candidates`):**
| id | full_name | phone | email | skills | years_experience | created_at |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| 1 | Hoàng Thiện Sơn | 0988123456 | thienson.ptit@gmail.com | Java, Spring Boot, ReactJS, Microservices, Docker, Kubernetes, MySQL, Spring AI | 3 | 2026-08-14 11:41:20 |

package air.platform;

import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@Controller
public class LabControlController {
    private final LabControlService control;

    public LabControlController(LabControlService control) {
        this.control = control;
    }

    @GetMapping({"/lab", "/lab/"})
    public String labPage() {
        return "forward:/lab/index.html";
    }

    @GetMapping({"/mail", "/mail/"})
    public String mailPage() {
        return "forward:/mail/index.html";
    }

    @GetMapping("/lab/status")
    @ResponseBody
    public Map<String, Object> status() {
        return control.status();
    }

    @PostMapping("/lab/scenarios/{scenario}")
    @ResponseBody
    public Map<String, Object> trigger(@PathVariable String scenario) {
        return control.trigger(scenario);
    }

    @PostMapping("/lab/reset")
    @ResponseBody
    public Map<String, Object> reset() {
        return control.reset();
    }

    @PostMapping("/lab/seed")
    @ResponseBody
    public Map<String, Object> seed() {
        return control.seed();
    }

    @ExceptionHandler(ResponseStatusException.class)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> handleStatus(ResponseStatusException ex) {
        String reason = ex.getReason() != null ? ex.getReason() : ex.getMessage();
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("detail", reason));
    }
}

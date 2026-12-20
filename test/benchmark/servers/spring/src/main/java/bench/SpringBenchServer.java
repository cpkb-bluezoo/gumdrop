package bench;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Spring Boot on Tomcat answering GET with 13 bytes. Configured on the command line. */
@SpringBootApplication
@RestController
public class SpringBenchServer {

    @GetMapping(value = "/", produces = "text/plain")
    public String hello() {
        return "Hello, World!";
    }

    public static void main(String[] args) {
        SpringApplication.run(SpringBenchServer.class, args);
    }
}

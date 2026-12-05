package com.example.vaultpoc;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/projects")
class ProjectController {
    private final JdbcClient jdbc;

    ProjectController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping
    List<Project> list() {
        return jdbc.sql("SELECT id, name FROM projects ORDER BY id")
                .query((row, index) -> new Project(row.getLong("id"), row.getString("name")))
                .list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Project create(@RequestBody CreateProject request) {
        String name = request.name();
        if (name == null || name.isBlank() || name.strip().length() > 120) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project name must contain 1–120 characters");
        }
        return jdbc.sql("INSERT INTO projects (name) VALUES (:name) RETURNING id, name")
                .param("name", name.strip())
                .query((row, index) -> new Project(row.getLong("id"), row.getString("name")))
                .single();
    }

    record CreateProject(String name) {}

    record Project(long id, String name) {}
}

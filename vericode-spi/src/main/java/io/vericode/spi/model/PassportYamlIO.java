package io.vericode.spi.model;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

public final class PassportYamlIO {

    private static final ObjectMapper YAML_MAPPER = configure(
            new ObjectMapper(new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER))
    );

    private static final ObjectMapper JSON_MAPPER = configure(new ObjectMapper());

    private PassportYamlIO() {
    }

    private static ObjectMapper configure(ObjectMapper mapper) {
        mapper.registerModule(new JavaTimeModule());
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        mapper.configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);
        return mapper;
    }

    public static PassportSpec read(Path yamlFile) {
        Objects.requireNonNull(yamlFile, "yamlFile must not be null");
        try {
            return fromYaml(Files.readString(yamlFile));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read passport YAML file: " + yamlFile, e);
        }
    }

    public static PassportSpec fromYaml(String yaml) {
        if (yaml == null || yaml.isBlank()) {
            throw new IllegalArgumentException("Passport YAML must not be null or blank");
        }
        try {
            PassportSpec spec = YAML_MAPPER.readValue(yaml, PassportSpec.class);
            validate(spec);
            return spec;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid passport YAML: " + e.getOriginalMessage(), e);
        }
    }

    public static String toYaml(PassportSpec spec) {
        Objects.requireNonNull(spec, "spec must not be null");
        try {
            return YAML_MAPPER.writeValueAsString(spec);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to serialize passport spec to YAML", e);
        }
    }

    public static ObjectMapper jsonMapper() {
        return JSON_MAPPER;
    }

    private static void validate(PassportSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("Passport spec must not be null");
        }
        if (spec.capsule() == null || spec.capsule().isBlank()) {
            throw new IllegalArgumentException("Passport spec requires non-blank 'capsule'");
        }
        if (spec.targetClass() == null || spec.targetClass().isBlank()) {
            throw new IllegalArgumentException("Passport spec requires non-blank 'targetClass'");
        }
        if (spec.entryMethod() == null || spec.entryMethod().isBlank()) {
            throw new IllegalArgumentException("Passport spec requires non-blank 'entryMethod'");
        }
        if (spec.rules() == null || spec.rules().isEmpty()) {
            throw new IllegalArgumentException("Passport spec requires at least one entry in 'rules'");
        }
    }
}

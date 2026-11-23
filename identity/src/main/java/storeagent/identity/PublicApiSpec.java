package storeagent.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/** Publish account and engine operations in the public OpenAPI document. */
@Component
class PublicApiSpec {
  private final ObjectMapper mapper;
  private final JsonNode accounts;

  PublicApiSpec(ObjectMapper mapper) throws IOException {
    this.mapper = mapper;
    try (var input = new ClassPathResource("accounts-openapi.json").getInputStream()) {
      accounts = mapper.readTree(input);
    }
  }

  void write(InputStream engine, OutputStream response) throws IOException {
    ObjectNode document = (ObjectNode) mapper.readTree(engine);
    ObjectNode paths = (ObjectNode) document.required("paths");
    ObjectNode schemas = (ObjectNode) document.at("/components/schemas");
    paths.setAll((ObjectNode) accounts.required("paths"));
    schemas.setAll((ObjectNode) accounts.required("schemas"));
    mapper.writeValue(response, document);
  }
}

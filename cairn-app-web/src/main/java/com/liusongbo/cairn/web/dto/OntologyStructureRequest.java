package com.liusongbo.cairn.web.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** {@code POST /api/v1/ontology-versions/{id}/structure} 的请求体。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OntologyStructureRequest(Integer rev, List<ConceptDraft> concepts) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ConceptDraft(
            String concept,
            String type,
            @JsonProperty("extends") List<String> extends_,
            String description) {
    }
}

package com.byteloomlabs.makru.agent.model;

/**
 * A tool offered to the model.
 * parametersJson is a JSON Schema object string, e.g.
 * {"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}
 */
public class ToolDef {
    public String name;
    public String description;
    public String parametersJson;

    public ToolDef(String name, String description, String parametersJson) {
        this.name = name;
        this.description = description;
        this.parametersJson = parametersJson;
    }
}

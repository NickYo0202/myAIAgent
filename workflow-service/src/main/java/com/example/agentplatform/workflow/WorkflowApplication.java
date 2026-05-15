package com.example.agentplatform.workflow;

import com.example.agentplatform.common.ApiResponse;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@SpringBootApplication
public class WorkflowApplication {
    public static void main(String[] args) {
        SpringApplication.run(WorkflowApplication.class, args);
    }
}

@RestController
@RequestMapping("/api/workflows")
class WorkflowController {
    @PostMapping("/execute")
    ApiResponse<WorkflowResult> execute(@RequestBody WorkflowDefinition workflow) {
        List<String> executionOrder = new DagExecutor().topologicalSort(workflow.nodes(), workflow.edges());
        return ApiResponse.success(new WorkflowResult(workflow.name(), executionOrder, "COMPLETED"));
    }
}

class DagExecutor {
    List<String> topologicalSort(List<WorkflowNode> nodes, List<WorkflowEdge> edges) {
        Map<String, Integer> indegree = new HashMap<>();
        Map<String, List<String>> graph = new HashMap<>();
        nodes.forEach(node -> {
            indegree.put(node.id(), 0);
            graph.put(node.id(), new ArrayList<>());
        });
        edges.forEach(edge -> {
            graph.getOrDefault(edge.source(), new ArrayList<>()).add(edge.target());
            indegree.computeIfPresent(edge.target(), (key, value) -> value + 1);
        });
        Deque<String> queue = new ArrayDeque<>();
        indegree.forEach((id, count) -> {
            if (count == 0) {
                queue.add(id);
            }
        });
        List<String> ordered = new ArrayList<>();
        while (!queue.isEmpty()) {
            String current = queue.removeFirst();
            ordered.add(current);
            for (String next : graph.getOrDefault(current, List.of())) {
                int count = indegree.computeIfPresent(next, (key, value) -> value - 1);
                if (count == 0) {
                    queue.add(next);
                }
            }
        }
        if (ordered.size() != nodes.size()) {
            throw new IllegalArgumentException("Workflow contains a cycle or disconnected edge");
        }
        return ordered;
    }
}

record WorkflowDefinition(String name, List<WorkflowNode> nodes, List<WorkflowEdge> edges) {
}

record WorkflowNode(String id, String type, Map<String, Object> config) {
}

record WorkflowEdge(String source, String target) {
}

record WorkflowResult(String workflowName, List<String> executionOrder, String status) {
}

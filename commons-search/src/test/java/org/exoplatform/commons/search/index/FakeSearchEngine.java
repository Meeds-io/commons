/**
 * This file is part of the Meeds project (https://meeds.io/).
 *
 * Copyright (C) 2026 Meeds Association contact@meeds.io
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 3 of the License, or (at your option) any later version.
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin Street, Fifth Floor, Boston, MA 02110-1301, USA.
 */
package org.exoplatform.commons.search.index;

import java.util.*;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.JSONValue;

import org.exoplatform.commons.search.es.client.ElasticAnswers;
import org.exoplatform.commons.search.es.client.ElasticClientException;
import org.exoplatform.commons.search.es.client.ElasticIndexingAuditTrail;
import org.exoplatform.commons.search.es.client.ElasticIndexingClient;
import org.exoplatform.commons.search.es.client.ElasticResponse;

/**
 * A search engine in memory, answering the HTTP requests of the indexing client:
 * indexes, their health, aliases, mappings' <code>_meta</code> and the copies it
 * runs in the background, which write a first document when they start, then the
 * others when the test makes them write or end, and which the test fails or
 * loses. It can restart: for a moment it then doesn't know its indexes, and
 * none of them is loaded.
 */
class FakeSearchEngine extends ElasticIndexingClient {

  static final class Index {
    /** The documents by identifier, each with the version of its content */
    final Map<String, String> documents = new LinkedHashMap<>();

    final Set<String>         aliases   = new LinkedHashSet<>();

    JSONObject                meta      = new JSONObject();
  }

  private static final class Copy {
    private final String              source;

    private final String              destination;

    private final Map<String, String> documents;

    /** "op_type": "create", documents of the destination are kept */
    private final boolean             createOnly;

    /** "conflicts": "proceed", a kept document doesn't fail the copy */
    private final boolean             proceed;

    private int                       conflicts;

    private boolean                   completed;

    private boolean                   failed;

    private boolean                   lost;

    /** Set when the copy read an index that wasn't loaded */
    private boolean                   fromRedIndex;

    /** The documents this copy has written already */
    private final Set<String>         written = new HashSet<>();

    private Copy(String source, String destination, Map<String, String> documents, boolean createOnly, boolean proceed) {
      this.source = source;
      this.destination = destination;
      this.documents = documents;
      this.createOnly = createOnly;
      this.proceed = proceed;
    }
  }

  private final Map<String, Index> indexes     = new LinkedHashMap<>();

  private final Map<String, Copy>  copies      = new LinkedHashMap<>();

  private final Set<String>        pipelines   = new HashSet<>();

  /** "METHOD path" of each request received, in order */
  private final List<String>       requests    = new ArrayList<>();

  private final List<String>       refusedOnce = new ArrayList<>();

  private final List<String>       lostOnce    = new ArrayList<>();

  private final Set<String>        appearing   = new HashSet<>();

  private final Map<String, Integer> passedRefusals = new HashMap<>();

  private final Set<String>        redIndexes  = new HashSet<>();

  /** What others do right after a request */
  private final Map<String, Runnable> followUps = new HashMap<>();

  private boolean                  formed      = true;

  /** The request as which the engine restarts, for a moment */
  private String                   restartingAt;

  private boolean                  formsAtNextWrite;

  FakeSearchEngine() {
    super(new ElasticIndexingAuditTrail());
  }

  Index addIndex(String name, String alias, String... documents) {
    Index index = new Index();
    if (alias != null) {
      index.aliases.add(alias);
    }
    Arrays.stream(documents).forEach(document -> index.documents.put(document, "1"));
    indexes.put(name, index);
    return index;
  }

  boolean exists(String index) {
    return indexes.containsKey(index);
  }

  Index index(String name) {
    return indexes.get(name);
  }

  /** @return the indexes the alias refers to */
  List<String> aliased(String alias) {
    return indexes.entrySet()
                  .stream()
                  .filter(entry -> entry.getValue().aliases.contains(alias))
                  .map(Map.Entry::getKey)
                  .toList();
  }

  long countExactly(String expected) {
    return requests.stream().filter(expected::equals).count();
  }

  long count(String requestPrefix) {
    return requests.stream().filter(request -> request.startsWith(requestPrefix)).count();
  }

  /** @return the number of requests that change something */
  long countChanges() {
    return requests.stream().filter(request -> !request.startsWith("GET ")).count();
  }

  /** The next request equal to this one is refused, and changes nothing */
  void refuseOnce(String request) {
    refusedOnce.add(request);
  }

  /** As {@link #refuseOnce(String)}, after the given number of them */
  void refuseOnceAfter(String request, int passed) {
    passedRefusals.put(request, passed);
  }

  /** The health of the index is red: no primary shard of it is loaded */
  void notLoaded(String index) {
    redIndexes.add(index);
  }

  /**
   * The engine restarts: the copies are lost, its cluster isn't formed, so that
   * it says of an index that there is none, and no index is loaded
   */
  void restart() {
    formed = false;
    loseCopies();
    redIndexes.addAll(indexes.keySet());
  }

  /**
   * The engine restarts as the next request equal to this one reaches it, and
   * knows its indexes again at the next write, which waits for them
   */
  void restartBriefly(String request) {
    restartingAt = request;
  }

  /** The engine knows its indexes again, none of them loaded yet */
  void formCluster() {
    formed = true;
  }

  void loadIndexes() {
    redIndexes.clear();
  }

  /** Runs the action once the next request equal to this one is done */
  void afterNext(String request, Runnable action) {
    followUps.put(request, action);
  }

  /** The next request equal to this one is done, and its answer is lost */
  void loseAnswerOnce(String request) {
    lostOnce.add(request);
  }

  /**
   * The index is created by someone else right after the next request that
   * finds it missing
   */
  void appearAfterNextLookup(String index) {
    appearing.add(index);
  }

  /** Each running copy writes one more document */
  void writeCopies() {
    runningCopies().forEach(copy -> write(copy, 1));
  }

  void completeCopies() {
    runningCopies().forEach(this::complete);
  }

  /** Completes the running copies that read the index, and no other */
  void completeCopiesOf(String source) {
    runningCopies().stream().filter(copy -> copy.source.equals(source)).forEach(this::complete);
  }

  /** Completes the oldest running copy only */
  void completeOneCopy() {
    complete(runningCopies().get(0));
  }

  private void complete(Copy copy) {
    write(copy, copy.documents.size());
    copy.failed = copy.conflicts > 0 && !copy.proceed;
    copy.completed = true;
  }

  /**
   * Writes the next documents of the copy. As a real engine, a write to an index
   * that doesn't exist creates it, without mapping
   */
  private void write(Copy copy, int number) {
    int left = number;
    for (Map.Entry<String, String> document : copy.documents.entrySet()) {
      if (left == 0) {
        return;
      }
      if (copy.written.add(document.getKey())) {
        left--;
        Map<String, String> destination = indexes.computeIfAbsent(copy.destination, name -> new Index()).documents;
        if (copy.createOnly && destination.containsKey(document.getKey())) {
          copy.conflicts++;
        } else {
          destination.put(document.getKey(), document.getValue());
        }
      }
    }
  }

  /** The running copies end with rejected documents, having copied one only */
  void failCopies() {
    runningCopies().forEach(copy -> {
      write(copy, copy.written.isEmpty() ? 1 : 0);
      copy.completed = true;
      copy.failed = true;
    });
  }

  /** The node running the copies stops: the engine no longer knows them */
  void loseCopies() {
    runningCopies().forEach(copy -> copy.lost = true);
  }

  private List<Copy> runningCopies() {
    return copies.values().stream().filter(copy -> !copy.completed && !copy.lost).toList();
  }

  @Override
  protected ElasticResponse sendHttpGetRequest(String url) {
    return handle("GET", url, null);
  }

  @Override
  protected ElasticResponse sendHttpPutRequest(String url, String content) {
    return handle("PUT", url, content);
  }

  @Override
  protected ElasticResponse sendHttpPostRequest(String url, String content) {
    return handle("POST", url, content);
  }

  @Override
  protected ElasticResponse sendHttpDeleteRequest(String url) {
    return handle("DELETE", url, null);
  }

  private ElasticResponse handle(String method, String url, String content) {
    String path = url.substring(urlClient.length());
    String request = method + " " + path;
    requests.add(request);
    if (request.equals(restartingAt)) {
      restartingAt = null;
      restart();
      formsAtNextWrite = true;
    }
    if (formsAtNextWrite && !"GET".equals(method)) {
      formsAtNextWrite = false;
      formCluster();
    }
    if (passedRefusals.containsKey(request)) {
      int passed = passedRefusals.get(request);
      if (passed == 0) {
        passedRefusals.remove(request);
        refusedOnce.add(request);
      } else {
        passedRefusals.put(request, passed - 1);
      }
    }
    if (refusedOnce.remove(request)) {
      return new ElasticResponse("{\"error\":{\"type\":\"refused\"},\"status\":500}", 500);
    }
    ElasticResponse response = apply(method, path, content);
    Runnable followUp = followUps.remove(request);
    if (followUp != null) {
      followUp.run();
    }
    if (lostOnce.remove(request)) {
      throw new ElasticClientException("Read timed out");
    }
    return response;
  }

  @SuppressWarnings("unchecked")
  private ElasticResponse apply(String method, String path, String content) {
    if (path.isEmpty()) {
      return ok(ElasticAnswers.answer(formed ? "cluster-info" : "cluster-info-not-formed"));
    } else if (!formed) {
      return "GET".equals(method) ? notFound() : new ElasticResponse("{\"status\":503}", 503);
    } else if (path.startsWith("/_cluster/health/")) {
      return getHealth(path.substring("/_cluster/health/".length(), path.indexOf('?')));
    } else if (path.equals("/_tasks?actions=*reindex&detailed=true")) {
      return getRunningCopies();
    } else if (path.equals("/_aliases")) {
      return "GET".equals(method) ? getAliases() : updateAliases(parse(content));
    } else if (path.equals("/_reindex?wait_for_completion=false&refresh=true")) {
      return startCopy(parse(content));
    } else if (path.startsWith("/_tasks/")) {
      return getTask(path.substring("/_tasks/".length()));
    } else if (path.startsWith("/_ingest/pipeline/")) {
      if ("PUT".equals(method)) {
        pipelines.add(path);
        return ok("{\"acknowledged\":true}");
      }
      return ok(pipelines.contains(path) ? "{\"pipeline\":{}}" : "{}");
    }
    String[] segments = path.substring(1).split("/");
    String name = segments[0];
    Index index = indexes.get(name);
    if (segments.length == 1 && "PUT".equals(method)) {
      return createIndex(name, parse(content));
    } else if (index == null) {
      if (appearing.remove(name)) {
        addIndex(name, null);
      }
      return notFound();
    } else if (segments.length == 1) {
      if ("DELETE".equals(method)) {
        indexes.remove(name);
      }
      return ok("{}");
    } else if (segments[1].equals("_alias")) {
      return ok("{}");
    } else if (segments[1].equals("_mapping") && "PUT".equals(method)) {
      index.meta = (JSONObject) parse(content).get("_meta");
      return ok("{\"acknowledged\":true}");
    } else if (segments[1].equals("_mapping")) {
      JSONObject mappings = new JSONObject();
      if (!index.meta.isEmpty()) {
        mappings.put("_meta", index.meta);
      }
      JSONObject answer = new JSONObject();
      answer.put(name, Collections.singletonMap("mappings", mappings));
      return ok(answer.toJSONString());
    }
    throw new AssertionError("Unexpected request " + method + " " + path);
  }

  private ElasticResponse createIndex(String name, JSONObject body) {
    if (indexes.containsKey(name)) {
      return new ElasticResponse("{\"error\":{\"type\":\"resource_already_exists_exception\"}}", 400);
    }
    Index index = addIndex(name, null);
    JSONObject mappings = (JSONObject) body.get("mappings");
    if (mappings != null && mappings.get("_meta") != null) {
      index.meta = (JSONObject) mappings.get("_meta");
    }
    return ok("{\"acknowledged\":true}");
  }

  @SuppressWarnings("unchecked")
  private ElasticResponse getAliases() {
    JSONObject answer = new JSONObject();
    indexes.forEach((name, index) -> {
      JSONObject aliases = new JSONObject();
      index.aliases.forEach(alias -> aliases.put(alias, new JSONObject()));
      answer.put(name, Collections.singletonMap("aliases", aliases));
    });
    return ok(answer.toJSONString());
  }

  private ElasticResponse updateAliases(JSONObject body) {
    List<Runnable> changes = new ArrayList<>();
    for (Object item : (JSONArray) body.get("actions")) {
      JSONObject action = (JSONObject) item;
      boolean removal = action.containsKey("remove");
      JSONObject options = (JSONObject) action.get(removal ? "remove" : "add");
      Index index = indexes.get(options.get("index"));
      String alias = (String) options.get("alias");
      // The actions of one request are applied together, or not at all
      if (index == null || (removal && !index.aliases.contains(alias))) {
        return notFound();
      }
      changes.add(removal ? () -> index.aliases.remove(alias) : () -> index.aliases.add(alias));
    }
    changes.forEach(Runnable::run);
    return ok("{\"acknowledged\":true}");
  }

  private ElasticResponse getHealth(String name) {
    if (!indexes.containsKey(name)) {
      return new ElasticResponse(ElasticAnswers.answer("health-unknown"), 408);
    }
    return ok(ElasticAnswers.answer(redIndexes.contains(name) ? "health-red" : "health-yellow"));
  }

  @SuppressWarnings("unchecked")
  private ElasticResponse getRunningCopies() {
    JSONObject answer = parse(ElasticAnswers.answer("tasks-running"));
    JSONObject node = (JSONObject) ((JSONObject) answer.get("nodes")).values().iterator().next();
    Object captured = ((JSONObject) node.get("tasks")).values().iterator().next();
    JSONObject tasks = new JSONObject();
    copies.forEach((id, copy) -> {
      if (!copy.completed && !copy.lost) {
        JSONObject task = parse(JSONValue.toJSONString(captured));
        task.put("description", "reindex from [" + copy.source + "] to [" + copy.destination + "]");
        tasks.put(id, task);
      }
    });
    if (tasks.isEmpty()) {
      return ok(ElasticAnswers.answer("tasks-none-running"));
    }
    node.put("tasks", tasks);
    return ok(answer.toJSONString());
  }

  private static JSONObject parse(String json) {
    return (JSONObject) JSONValue.parse(json);
  }

  private ElasticResponse startCopy(JSONObject body) {
    String sourceName = (String) ((JSONObject) body.get("source")).get("index");
    Index source = indexes.get(sourceName);
    if (source == null) {
      return notFound();
    }
    String task = "node:" + (copies.size() + 1);
    JSONObject destination = (JSONObject) body.get("dest");
    Copy copy = new Copy(sourceName,
                         (String) destination.get("index"),
                         new LinkedHashMap<>(source.documents),
                         "create".equals(destination.get("op_type")),
                         "proceed".equals(body.get("conflicts")));
    copies.put(task, copy);
    if (redIndexes.contains(sourceName)) {
      // The copy is accepted, then its search is refused
      copy.completed = true;
      copy.failed = true;
      copy.fromRedIndex = true;
    } else if (redIndexes.contains(copy.destination)) {
      // Accepted, then its writes wait for a shard that isn't placed, and fail
      copy.completed = true;
      copy.failed = true;
    } else {
      write(copy, 1);
    }
    return ok("{\"task\":\"" + task + "\"}");
  }

  @SuppressWarnings("unchecked")
  private ElasticResponse getTask(String task) {
    Copy copy = copies.get(task);
    if (copy == null || copy.lost) {
      return new ElasticResponse(ElasticAnswers.answer("task-unknown"), 404);
    }
    String captured = copy.fromRedIndex ? "task-red-source"
                                        : copy.failed ? "task-refused" : copy.completed ? "task-ended" : "task-running";
    JSONObject answer = parse(ElasticAnswers.answer(captured));
    JSONObject status = (JSONObject) ((JSONObject) answer.get("task")).get("status");
    status.put("total", copy.documents.size());
    status.put("created", copy.written.size());
    // The answer about a copy that couldn't read its index has an error only
    JSONObject response = (JSONObject) answer.get("response");
    if (response != null) {
      response.put("version_conflicts", copy.conflicts);
    }
    return ok(answer.toJSONString());
  }

  private static ElasticResponse ok(String body) {
    return new ElasticResponse(body, 200);
  }

  private static ElasticResponse notFound() {
    return new ElasticResponse("{\"error\":{\"type\":\"resource_not_found_exception\"},\"status\":404}", 404);
  }
}

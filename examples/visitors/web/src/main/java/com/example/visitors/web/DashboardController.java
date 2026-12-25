package com.example.visitors.web;

import com.example.visitors.greeting.Greeting;
import com.example.visitors.greeting.GreetingService;
import jolt.api.Ids;
import jolt.web.Body;
import jolt.web.Controller;
import jolt.web.Delete;
import jolt.web.Get;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.Patch;
import jolt.web.Post;
import jolt.web.Put;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** HTTP routes; Jolt generates direct handlers from these annotations. */
@Controller
public final class DashboardController {
    public record EchoInput(String message) {}
    public record EchoOutput(String method, String message, int bytes, int calls) {}

    private final String id = Ids.shortId(this);
    private final GreetingService greetings;
    private final String page = pageText();
    private int echoCalls;

    public DashboardController(GreetingService greetings) {
        if (!greetings.bootstrapAllowed()) throw new AssertionError("intentional bootstrap failure");
        this.greetings = greetings;
    }

    @Get("/")
    public HttpResponse<byte[]> dashboard() { return HttpResponse.html(page); }

    /** Jolt creates this object again when the file changes. */
    private static String pageText() {
        try (InputStream content = DashboardController.class.getResourceAsStream("dashboard.html")) {
            return new String(content.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Get("/api/greet")
    public HttpResponse<Greeting> greet(HttpRequest request) {
        return HttpResponse.ok(greetings.greet(request.query("name", "world"), id));
    }

    @Get("/api/stats")
    public HttpResponse<Greeting> stats(HttpRequest request) {
        return HttpResponse.ok(greetings.stats(request.query("name", "world"), id));
    }

    @Post("/api/echo")
    @Post("/api/echo-alias")
    @Put("/api/echo")
    @Patch("/api/echo")
    @Delete("/api/echo")
    public synchronized HttpResponse<List<EchoOutput>> echo(HttpRequest request, @Body EchoInput input) {
        echoCalls++;
        return HttpResponse.ok(List.of(new EchoOutput(
                        request.method(), input.message(), request.body().length, echoCalls)))
                .status(request.method().equals("POST") ? 201 : 200)
                .header("X-Jolt-Echo", "set")
                .addHeader("X-Jolt-Echo", "add");
    }

    @Get("/health")
    public HttpResponse<byte[]> health() { return HttpResponse.json("{\"status\":\"up\"}"); }
}

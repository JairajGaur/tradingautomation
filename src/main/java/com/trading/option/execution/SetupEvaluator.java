package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Only numeric features and the validated rejection flag cross this boundary. */
final class SetupEvaluator {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PYTHON = System.getenv().getOrDefault("OPTIONS_EVALUATOR_PYTHON","python3");
    private static volatile String script;

    static final class Unavailable extends IllegalStateException {
        Unavailable(Exception cause) { super("Setup evaluation unavailable, new signals blocked",cause); }
    }

    private static String script() throws IOException {
        if (script==null) {
            try(var in=SetupEvaluator.class.getResourceAsStream("/options/evaluate.py")) {
                if(in==null) throw new IOException("Missing setup evaluator resource");
                script=new String(in.readAllBytes(),StandardCharsets.UTF_8);
            }
        }
        return script;
    }

    static String classify(Map<String,?> features) {
        return classify(features,PYTHON);
    }

    static String classify(Map<String,?> features,String interpreter) {
        Process child=null;
        try {
            byte[] request=JSON.writeValueAsBytes(features);
            if(request.length>3500) throw new IOException("Unexpected evaluator input size");
            var command=new ProcessBuilder(interpreter,"-I","-S","-B","-c",script());
            command.environment().clear();
            command.directory(new File(System.getProperty("java.io.tmpdir")));
            command.redirectError(ProcessBuilder.Redirect.DISCARD);
            child=command.start();
            try(var input=child.getOutputStream()) { input.write(request); }
            if(!child.waitFor(2,TimeUnit.SECONDS) || child.exitValue()!=0)
                throw new IOException("Setup evaluator timed out or failed");
            String result;
            try(var output=child.getInputStream()) {
                result=new String(output.readNBytes(32),StandardCharsets.US_ASCII);
            }
            boolean wick="underlying".equals(features.get("kind")) || Boolean.TRUE.equals(features.get("wick"));
            if(!result.matches(wick?"(none|wick)\\n":"(none|reversal|fresh|continuation)\\n"))
                throw new IOException("Invalid evaluator label");
            return result.strip();
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Unavailable(interrupted);
        } catch(IOException failure) {
            throw new Unavailable(failure);
        } finally {
            if(child!=null && child.isAlive()) child.destroyForcibly();
        }
    }
}

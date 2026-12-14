package com.jujin.freeway.cloud.member;

import com.jujin.freeway.cloud.CloudKeys;
import com.jujin.freeway.cloud.identity.HttpServiceDeclaration;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.symbol.KnownKeys;

import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MemberKnownKeysTest {

    @Test
    void declaresTheApplicationNameFallbackItsDeclarationReads() {
        try (Container container = Freeway.create(new MemberModule())) {
            Set<String> keys = container.extension(KnownKeys.class).all().stream()
                .flatMap(known -> known.keys().stream())
                .collect(Collectors.toSet());
            assertTrue(keys.contains(CloudKeys.APP_NAME),
                "HttpServiceDeclaration reads freeway.app.name even without CloudModule");
        }
    }
}

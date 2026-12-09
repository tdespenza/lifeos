package com.lifeos.trustledger.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lifeos.trustledger.access.TrustAccessService;
import com.lifeos.trustledger.access.TrustAuthenticationFailure;
import com.lifeos.trustledger.access.TrustAuthorizationDenied;
import com.lifeos.trustledger.access.TrustAuthorizationResource;
import com.lifeos.trustledger.access.TrustSubject;
import com.lifeos.trustledger.anchor.TrustDigestAnchorService;
import com.lifeos.trustledger.anchor.TrustDigestAnchorState;
import com.lifeos.trustledger.anchor.TrustRootAnchorStatus;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(TrustRootAnchorController.class)
class TrustRootAnchorControllerContractTest {

    private static final String PATH = "/api/v1/trust/merkle-root-anchors";
    private static final String ROOT = "a".repeat(64);
    private static final String BODY = "{\"root\":\"" + ROOT + "\"}";
    private static final String BEARER = "Bearer synthetic-owner";
    private final TrustSubject owner = new TrustSubject(UUID.randomUUID(), UUID.randomUUID(), "password", ROOT);

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private TrustAccessService access;

    @MockitoBean
    private TrustDigestAnchorService service;

    @Test
    void returnsTrackingLocationAndUsesSeparateCreateAndReadPermissions() throws Exception {
        UUID id = UUID.randomUUID();
        var request = new TrustRootAnchorStatus(id, TrustDigestAnchorState.PENDING, null, null, null, null, null);
        when(access.authenticate(BEARER)).thenReturn(owner);
        when(service.requestRoot(owner, ROOT, "same-key")).thenReturn(request);
        when(service.rootStatus(owner, id)).thenReturn(Optional.of(request));

        mvc.perform(post(PATH).header("Authorization", BEARER).header("Idempotency-Key", "same-key")
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isAccepted()).andExpect(header().string("Location", PATH + "/" + id))
                .andExpect(jsonPath("$.trackingId").value(id.toString())).andExpect(jsonPath("$.state").value("PENDING"))
                .andExpect(jsonPath("$.transactionHash").doesNotExist());
        mvc.perform(get(PATH + "/" + id).header("Authorization", BEARER)).andExpect(status().isOk());
        verify(access).authorize(owner, "trust:anchor-create", TrustAuthorizationResource.forSubject(owner));
        verify(access).authorize(owner, "trust:credential-verify", TrustAuthorizationResource.forSubject(owner));

        var context = new ServerRequestObservationContext(
                new MockHttpServletRequest("GET", PATH + "/" + id), new MockHttpServletResponse());
        assertThat(new TrustRootAnchorHttpTrace().httpUrl(context).getValue()).isEqualTo(PATH + "/{trackingId}");
    }

    @Test
    void rejectsUnauthenticatedOrUnauthorizedCallsBeforeTheyReachTheStore() throws Exception {
        when(access.authenticate(null)).thenThrow(new TrustAuthenticationFailure());
        mvc.perform(post(PATH).header("Idempotency-Key", "key").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isUnauthorized());

        when(access.authenticate(BEARER)).thenReturn(owner);
        doThrow(new TrustAuthorizationDenied()).when(access)
                .authorize(owner, "trust:credential-verify", TrustAuthorizationResource.forSubject(owner));
        mvc.perform(get(PATH + "/" + UUID.randomUUID()).header("Authorization", BEARER))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void acceptsOnlyTheRootStringAndReturnsAnEmpty404ForUnknownRequests() throws Exception {
        when(access.authenticate(BEARER)).thenReturn(owner);
        mvc.perform(post(PATH).header("Authorization", BEARER).header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"root\":\"" + ROOT + "\",\"owner\":\"private\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
        UUID missing = UUID.randomUUID();
        when(service.rootStatus(owner, missing)).thenReturn(Optional.empty());
        mvc.perform(get(PATH + "/" + missing).header("Authorization", BEARER))
                .andExpect(status().isNotFound()).andExpect(result -> assertThat(result.getResponse()
                        .getContentAsString()).isEmpty());
    }
}

package com.finalexec.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.config.ModelHolder;
import com.finalexec.npdev.service.CrossTenantGovernanceService;
import com.finalexec.npdev.service.PanelRuntime;
import com.finalexec.npdev.service.PublicationChainReferenceResolver;
import com.npdev.dsl.v1.compiled.CompiledFlow;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generated.runtime.service.KernelFacade;
import com.npdev.kernel.ExecutionContext;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DirectExecutionGatewaySystemFlowTest {

    @Test
    void aRunAsSystemFlowIsNotStartedForWhoeverAsks() {
        CompiledFlow flow = mock(CompiledFlow.class);
        when(flow.getRunAs()).thenReturn("system");
        CompiledModel model = mock(CompiledModel.class);
        when(model.findFlow("SystemSweep")).thenReturn(Optional.of(flow));
        ModelHolder holder = mock(ModelHolder.class);
        when(holder.get()).thenReturn(model);
        KernelFacade kernel = mock(KernelFacade.class);
        DirectExecutionGateway gateway = new DirectExecutionGateway(new ObjectMapper(), kernel, holder,
                mock(CrossTenantGovernanceService.class), mock(PublicationChainReferenceResolver.class),
                mock(PanelRuntime.class));
        DirectExecutionRequest request = new DirectExecutionRequest();
        request.setTenantId("default");
        request.setFlowName("SystemSweep");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> gateway.execute(request, ExecutionContext.anonymous()));

        assertEquals("flowName is not present in the compiled model.", refused.getMessage());
        verifyNoInteractions(kernel);
    }
}

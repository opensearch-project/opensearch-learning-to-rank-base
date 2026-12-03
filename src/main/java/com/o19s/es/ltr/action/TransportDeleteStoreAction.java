/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.o19s.es.ltr.action;

import org.opensearch.action.admin.indices.delete.DeleteIndexRequest;
import org.opensearch.action.support.ActionFilters;
import org.opensearch.action.support.HandledTransportAction;
import org.opensearch.action.support.clustermanager.AcknowledgedResponse;
import org.opensearch.cluster.service.ClusterService;
import org.opensearch.common.inject.Inject;
import org.opensearch.core.action.ActionListener;
import org.opensearch.tasks.Task;
import org.opensearch.transport.TransportService;

import com.o19s.es.ltr.action.DeleteStoreAction.DeleteStoreRequest;
import com.o19s.es.ltr.feature.store.index.StoreIndices;
import com.o19s.es.ltr.utils.PluginClient;

/** Deletes a feature store index as the plugin subject, once the caller is allowed to run this action. */
public class TransportDeleteStoreAction extends HandledTransportAction<DeleteStoreRequest, AcknowledgedResponse> {
    private final TransportService transportService;
    private final ClusterService clusterService;
    private final PluginClient pluginClient;

    /**
     * Creates the action.
     *
     * @param transportService the transport service
     * @param actionFilters the action filters
     * @param clusterService resolves the store name against the cluster state
     * @param pluginClient deletes the store index as the plugin subject
     */
    @Inject
    public TransportDeleteStoreAction(
        TransportService transportService,
        ActionFilters actionFilters,
        ClusterService clusterService,
        PluginClient pluginClient
    ) {
        super(DeleteStoreAction.NAME, transportService, actionFilters, DeleteStoreRequest::new);
        this.transportService = transportService;
        this.clusterService = clusterService;
        this.pluginClient = pluginClient;
    }

    @Override
    protected void doExecute(Task task, DeleteStoreRequest request, ActionListener<AcknowledgedResponse> listener) {
        StoreIndices.requireConcrete(clusterService.state(), request.getStore());
        // The default options do not follow an alias and allow a closed store, as on main.
        DeleteIndexRequest deleteIndexRequest = new DeleteIndexRequest(request.getStore());
        deleteIndexRequest.setParentTask(transportService.getLocalNode().getId(), task.getId());
        pluginClient.admin().indices().delete(deleteIndexRequest, listener);
    }
}

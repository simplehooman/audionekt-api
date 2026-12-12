{{/*
Shared helpers for the audionekt service charts. Each service chart sets `name` in its values
and renders these with `include "audionekt.<thing>" .`.
*/}}

{{/* The service's name: core-api, bff, martin. Also its `app` label. */}}
{{- define "audionekt.name" -}}
{{- required "values.name is required" .Values.name -}}
{{- end -}}

{{/* Labels selectors match on. `app` is what NetworkPolicies (P4-13) key on. */}}
{{- define "audionekt.selectorLabels" -}}
app: {{ include "audionekt.name" . }}
app.kubernetes.io/name: {{ include "audionekt.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{- define "audionekt.labels" -}}
{{ include "audionekt.selectorLabels" . }}
app.kubernetes.io/part-of: audionekt
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" }}
{{- end -}}

{{/* Name of the Secret `task k8s:secrets` creates from .env; charts never create it. */}}
{{- define "audionekt.secretName" -}}
{{- printf "%s-secrets" (include "audionekt.name" .) -}}
{{- end -}}

{{/* One ServiceAccount per service; Istio identities attach to these in Phase 10. No API token. */}}
{{- define "audionekt.serviceAccount" -}}
apiVersion: v1
kind: ServiceAccount
metadata:
  name: {{ include "audionekt.name" . }}
  labels:
    {{- include "audionekt.labels" . | nindent 4 }}
automountServiceAccountToken: false
{{- end -}}

{{/* Non-secret settings, as environment variables. */}}
{{- define "audionekt.configMap" -}}
apiVersion: v1
kind: ConfigMap
metadata:
  name: {{ include "audionekt.name" . }}
  labels:
    {{- include "audionekt.labels" . | nindent 4 }}
data:
  {{- range $key, $value := .Values.env }}
  {{ $key }}: {{ $value | toString | quote }}
  {{- end }}
{{- end -}}

{{- define "audionekt.service" -}}
apiVersion: v1
kind: Service
metadata:
  name: {{ include "audionekt.name" . }}
  labels:
    {{- include "audionekt.labels" . | nindent 4 }}
spec:
  type: ClusterIP
  selector:
    {{- include "audionekt.selectorLabels" . | nindent 4 }}
  ports:
    - name: http
      port: {{ .Values.service.port }}
      targetPort: http
{{- end -}}

{{/*
The service's Deployment: non-root, read-only root filesystem (a writable /tmp emptyDir),
no privilege escalation, all capabilities dropped. Config from the ConfigMap, secrets from
the Secret, probes and resources from values.
*/}}
{{- define "audionekt.deployment" -}}
apiVersion: apps/v1
kind: Deployment
metadata:
  name: {{ include "audionekt.name" . }}
  labels:
    {{- include "audionekt.labels" . | nindent 4 }}
spec:
  replicas: {{ .Values.replicas }}
  selector:
    matchLabels:
      {{- include "audionekt.selectorLabels" . | nindent 6 }}
  template:
    metadata:
      labels:
        {{- include "audionekt.labels" . | nindent 8 }}
      annotations:
        # Roll the pods when their config changes.
        checksum/config: {{ include "audionekt.configMap" . | sha256sum }}
        {{- with .Values.configFileTemplate }}
        checksum/config-file: {{ include . $ | sha256sum }}
        {{- end }}
        {{- with .Values.podAnnotations }}
        {{- toYaml . | nindent 8 }}
        {{- end }}
    spec:
      serviceAccountName: {{ include "audionekt.name" . }}
      automountServiceAccountToken: false
      securityContext:
        runAsNonRoot: true
        runAsUser: {{ .Values.securityContext.runAsUser }}
        runAsGroup: {{ .Values.securityContext.runAsGroup }}
        fsGroup: {{ .Values.securityContext.runAsGroup }}
        seccompProfile:
          type: RuntimeDefault
      containers:
        - name: {{ include "audionekt.name" . }}
          image: {{ printf "%s:%s" (required "image.repository is required" .Values.image.repository) (required "image.tag is required" (toString .Values.image.tag)) | quote }}
          imagePullPolicy: {{ .Values.image.pullPolicy }}
          {{- with .Values.args }}
          args:
            {{- toYaml . | nindent 12 }}
          {{- end }}
          ports:
            - name: http
              containerPort: {{ .Values.containerPort }}
          envFrom:
            - configMapRef:
                name: {{ include "audionekt.name" . }}
            {{- if .Values.secret }}
            - secretRef:
                name: {{ include "audionekt.secretName" . }}
            {{- end }}
          securityContext:
            allowPrivilegeEscalation: false
            readOnlyRootFilesystem: {{ .Values.securityContext.readOnlyRootFilesystem }}
            capabilities:
              drop: ["ALL"]
          {{- with .Values.probes.startup }}
          startupProbe:
            {{- toYaml . | nindent 12 }}
          {{- end }}
          livenessProbe:
            {{- required "probes.liveness is required" .Values.probes.liveness | toYaml | nindent 12 }}
          readinessProbe:
            {{- required "probes.readiness is required" .Values.probes.readiness | toYaml | nindent 12 }}
          resources:
            {{- required "resources is required" .Values.resources | toYaml | nindent 12 }}
          volumeMounts:
            - name: tmp
              mountPath: /tmp
            {{- with .Values.extraVolumeMounts }}
            {{- toYaml . | nindent 12 }}
            {{- end }}
      volumes:
        - name: tmp
          emptyDir:
            sizeLimit: 256Mi
        {{- with .Values.extraVolumes }}
        {{- toYaml . | nindent 8 }}
        {{- end }}
{{- end -}}

{{/* Traefik Ingress for `.Values.ingress.paths` on `.Values.ingress.host`; nothing when disabled. */}}
{{- define "audionekt.ingress" -}}
{{- if .Values.ingress.enabled -}}
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: {{ include "audionekt.name" . }}
  labels:
    {{- include "audionekt.labels" . | nindent 4 }}
spec:
  ingressClassName: {{ .Values.ingress.className }}
  rules:
    - host: {{ .Values.ingress.host | quote }}
      http:
        paths:
          {{- range .Values.ingress.paths }}
          - path: {{ . }}
            pathType: Prefix
            backend:
              service:
                name: {{ include "audionekt.name" $ }}
                port:
                  name: http
          {{- end }}
{{- end -}}
{{- end -}}

{{/*
Pod spec for a run-to-completion pod (CronJob or Job), with the same rules as the Deployment:
its ServiceAccount, no API token, non-root, read-only root filesystem with a /tmp emptyDir,
no privilege escalation, all capabilities dropped. No ports or probes. Call it with
(dict "root" $ "args" (list "sync" "osm")).
*/}}
{{- define "audionekt.jobPodSpec" -}}
{{- $root := .root -}}
serviceAccountName: {{ include "audionekt.name" $root }}
automountServiceAccountToken: false
restartPolicy: Never
securityContext:
  runAsNonRoot: true
  runAsUser: {{ $root.Values.securityContext.runAsUser }}
  runAsGroup: {{ $root.Values.securityContext.runAsGroup }}
  fsGroup: {{ $root.Values.securityContext.runAsGroup }}
  seccompProfile:
    type: RuntimeDefault
containers:
  - name: {{ include "audionekt.name" $root }}
    image: {{ printf "%s:%s" (required "image.repository is required" $root.Values.image.repository) (required "image.tag is required" (toString $root.Values.image.tag)) | quote }}
    imagePullPolicy: {{ $root.Values.image.pullPolicy }}
    args:
      {{- toYaml .args | nindent 6 }}
    envFrom:
      - configMapRef:
          name: {{ include "audionekt.name" $root }}
      {{- if $root.Values.secret }}
      - secretRef:
          name: {{ include "audionekt.secretName" $root }}
      {{- end }}
    securityContext:
      allowPrivilegeEscalation: false
      readOnlyRootFilesystem: {{ $root.Values.securityContext.readOnlyRootFilesystem }}
      capabilities:
        drop: ["ALL"]
    resources:
      {{- required "resources is required" $root.Values.resources | toYaml | nindent 6 }}
    volumeMounts:
      - name: tmp
        mountPath: /tmp
volumes:
  - name: tmp
    emptyDir:
      sizeLimit: 1Gi
{{- end -}}

{{- define "network-policies.labels" -}}
app.kubernetes.io/part-of: audionekt
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
{{- end -}}

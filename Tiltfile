# Tilt inner loop for the local k3d cluster (P4-13, `task k8s:dev`; deploy/README.md).
# Builds every image, pushes it to the k3d registry and deploys the Helm charts with the same
# settings as `task k8s:deploy`. Edits to the BFF's sources are synced into its pod and
# reloaded without a rebuild; the other services rebuild on save.
# Run `task infra:up`, `task k8s:up` and `task k8s:secrets` first.

allow_k8s_contexts('k3d-audionekt')
default_registry('localhost:5111', host_from_cluster='audionekt-registry:5111')
namespace = 'audionekt'
# `helm dependency build` (below) writes these; watching them would reload the Tiltfile forever.
watch_settings(ignore=['deploy/helm/*/charts', 'deploy/helm/*/tmpcharts-*', 'deploy/helm/*/Chart.lock'])


def dotenv(path):
    """The KEY=value lines of path (.env), as a dict."""
    env = {}
    for line in str(read_file(path, '')).splitlines():
        line = line.strip()
        if line and not line.startswith('#') and '=' in line:
            key, value = line.split('=', 1)
            env[key.strip()] = value.strip()
    return env


env = dotenv('.env')


def chart(name, set=[]):
    """Renders deploy/helm/<name> (helm template) into Tilt's manifests."""
    local('helm dependency build deploy/helm/%s' % name, quiet=True)
    k8s_yaml(helm('deploy/helm/' + name, name=name, namespace=namespace, set=set))


def image(name):
    """Helm --set flags pointing a chart at the image Tilt builds for it."""
    return ['image.repository=audionekt/' + name, 'image.tag=dev']


# --- Images ---
docker_build('audionekt/core-api', 'services/core-api')
docker_build('audionekt/realtime', 'services/realtime')
docker_build('audionekt/ingestion', 'services/ingestion')
docker_build(
    'audionekt/bff', '.',
    dockerfile='deploy/tilt/bff.Dockerfile',
    only=['package.json', 'pnpm-lock.yaml', 'pnpm-workspace.yaml', 'apps/bff', 'packages/contracts/package.json'],
    ignore=['apps/bff/node_modules', 'apps/bff/dist', 'apps/bff/test'],
    live_update=[
        fall_back_on(['package.json', 'pnpm-lock.yaml', 'apps/bff/package.json', 'apps/bff/tsconfig.json']),
        sync('apps/bff/src', '/app/apps/bff/src'),
    ],
)

# --- Charts, with deploy.sh's settings from .env ---
origins = env.get('REALTIME_ALLOWED_ORIGINS', 'http://localhost:3000') + ',http://audionekt.localhost'
chart('network-policies')
chart('core-api', image('core-api') + [
    'env.AUTH_DEV_LOGIN=' + env.get('AUTH_DEV_LOGIN', 'false'),
    'env.ADMIN_IDENTITIES=' + env.get('ADMIN_IDENTITIES', '').replace(',', '\\,'),
    'env.DB_NAME=' + env['POSTGRES_DB'],
])
# Live update writes into the pod, so the dev BFF's root filesystem is writable.
chart('bff', image('bff') + ['securityContext.readOnlyRootFilesystem=false'])
chart('martin', ['env.POSTGRES_DB=' + env['POSTGRES_DB']])
chart('realtime', image('realtime') + ['env.REALTIME_ALLOWED_ORIGINS=' + origins.replace(',', '\\,')])
chart('ingestion', image('ingestion') + [
    'env.DB_NAME=' + env['POSTGRES_DB'],
    'env.INGEST_MODE=' + env.get('INGEST_MODE', 'fixtures'),
])

# --- Resources in the Tilt UI, grouped by label ---
local_resource(
    'traefik-config', 'kubectl apply -f deploy/k3d/traefik.yaml',
    deps=['deploy/k3d/traefik.yaml'], labels=['cluster'],
)
k8s_resource(
    new_name='network-policies', labels=['cluster'],
    objects=[n + ':networkpolicy' for n in [
        'default-deny-ingress', 'bff-from-ingress', 'realtime-from-ingress',
        'martin-from-ingress', 'core-api-from-clients',
    ]],
)


def owned(name, kinds):
    """Object selectors for a chart's non-workload objects, so they show under its resource."""
    return ['%s:%s' % (name, kind) for kind in kinds]


k8s_resource('core-api', labels=['api'], objects=owned('core-api', ['serviceaccount', 'configmap']))
k8s_resource(
    'bff', labels=['api'], resource_deps=['core-api'],
    objects=owned('bff', ['serviceaccount', 'configmap', 'ingress']),
    links=[link('http://audionekt.localhost/graphql', 'GraphQL')],
)
k8s_resource(
    'realtime', labels=['api'], resource_deps=['core-api'],
    objects=owned('realtime', ['serviceaccount', 'configmap', 'ingress']),
)
k8s_resource(
    'martin', labels=['tiles'],
    objects=owned('martin', ['serviceaccount', 'configmap', 'ingress']) + ['martin-config:configmap'],
    links=[link('http://audionekt.localhost/tiles/catalog', 'Tile catalog')],
)
# The seed Job runs once core-api has migrated; the CronJobs only schedule runs.
k8s_resource(
    'ingestion-seed', labels=['ingestion'], resource_deps=['core-api'],
    objects=owned('ingestion', ['serviceaccount', 'configmap']),
)
for source in ['ticketmaster', 'osm', 'overture', 'neighborhoods']:
    k8s_resource('ingestion-' + source, labels=['ingestion'], resource_deps=['ingestion-seed'])

"""Validate and stage the public server and plugin SDK from the current build."""

from pathlib import Path
from shutil import copyfile
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from release_common import extract_distribution_zip, sha256_file


def main() -> None:
    root = Path(__file__).resolve().parents[1]
    license_text = (root / 'LICENSE').read_bytes()
    server = root / 'server-launcher/build/distributions/tserver.zip'
    sdk_dir = root / 'dist/plugin-api'
    sdk_files = [sdk_dir / f'tserver-plugin-api-0.1.0{suffix}.jar' for suffix in ('', '-sources')]

    with TemporaryDirectory() as scratch:
        package = extract_distribution_zip(server, Path(scratch))
        if (package / 'engine').exists():
            raise ValueError('Public ZIP must exclude official engine resources')
        if (package / 'LICENSE').read_bytes() != license_text:
            raise ValueError('Server license differs from source license')

    for sdk in sdk_files:
        with ZipFile(sdk) as archive:
            if archive.testzip() is not None or archive.read('META-INF/LICENSE') != license_text:
                raise ValueError(f'Invalid SDK archive or license: {sdk.name}')

    output = root / 'build/public-release'
    output.mkdir(parents=True, exist_ok=True)
    files = [Path(copyfile(source, output / name)) for source, name in [
        (server, 'tserver-local.zip'), *((sdk, sdk.name) for sdk in sdk_files),
    ]]
    (output / 'SHA256SUMS.txt').write_text(
        ''.join(f'{sha256_file(path)}  {path.name}\n' for path in files), encoding='ascii', newline='\n'
    )


if __name__ == '__main__':
    main()

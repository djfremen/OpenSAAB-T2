"""Display identity comes from the exact installed package metadata."""
import json,re
from pathlib import Path
def display(app):
    metadata=json.loads((Path(app)/'build.json').read_text())
    version=metadata['version']
    if not re.fullmatch(r'\d+\.\d+\.\d+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?',version) or metadata.get('architecture')!='x86_64':
        raise ValueError('Invalid packaged program identity')
    expected='OpenSAAB '+version+' x86_64'
    if metadata.get('program_display_name')!=expected:raise ValueError('Packaged display identity differs')
    return expected
